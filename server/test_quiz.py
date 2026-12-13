"""Run with python -m unittest discover -s server."""
import tempfile
from dataclasses import replace
from pathlib import Path
from unittest import IsolatedAsyncioTestCase
from unittest.mock import patch

from aiohttp import FormData, web
from aiohttp.test_utils import TestClient, TestServer

from app import create_app
from config import load_config
from quiz_common import QuizError

MODEL = "codex:demo:low"
IMAGE = b"\x89PNG\r\n\x1a\n123456"
TEXT = "【题目】1+1\n【答案】2\n【解析】相加"


class DualEngineTest(IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.threads = []
        self.mode = "ok"
        self.calls = []
        mock = web.Application()
        mock.router.add_get("/", self.fake_server)
        remote = TestServer(mock)
        await remote.start_server()
        self.addAsyncCleanup(remote.close)
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        with patch.dict("os.environ", {"SNAPQUIZ_CODEX_MODELS": "demo:low"}, clear=True):
            cfg = replace(load_config(), records_dir=tmp.name, updates_dir=tmp.name,
                          codex_url=str(remote.make_url("/").with_scheme("ws")))
        self.root = Path(tmp.name)
        app = create_app(cfg)
        self.runner = app["runner"]
        self.client = TestClient(TestServer(app))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)

    async def fake_server(self, request):
        ws = web.WebSocketResponse()
        await ws.prepare(request)
        async for frame in ws:
            req = frame.json()
            method = req["method"]
            self.calls.append(method)
            if "id" not in req:
                continue
            p = req["params"]
            result = {}
            if method == "model/list":
                result = {"data": [dict(id="demo", model="demo", inputModalities=["image"],
                                       supportedReasoningEfforts=[dict(reasoningEffort="low")])]}
            if method == "thread/start":
                self.threads.append(p)
                result = dict(thread=dict(id=str(len(self.threads))), sandbox=dict(type="readOnly"),
                              approvalPolicy="never")
            if method == "turn/start":
                self.last = p
                result = {"turn": {"id": "t"}}
            await ws.send_json(dict(id=req["id"], result=result))
            if method == "turn/start":
                async def event(name, **args):
                    await ws.send_json(dict(method=name, params=dict(threadId=p["threadId"], **args)))
                if self.mode == "tool":
                    await event("item/started", item=dict(type="commandExecution"))
                elif self.mode == "ok":
                    await event("item/agentMessage/delta", delta=TEXT)
                    await event("turn/completed", turn=dict(id="t", status="completed"))
        return ws

    async def solve(self, stream=False, model=MODEL):
        data = FormData()
        data.add_field("image", IMAGE, filename="test.png")
        data.add_field("model", model)
        data.add_field("stream", str(stream))
        return await self.client.post("/api/solve", data=data)

    async def test_models_and_both_response_formats(self):
        models = await (await self.client.get("/api/models")).json()
        self.assertEqual(models["models"][-1]["id"], MODEL)
        self.assertIs(self.runner.engine(models["default_model"]), self.runner.agy)
        self.assertEqual((await self.solve(model="codex:unknown")).status, 400)
        warm = await self.client.post("/api/warmup", json={"model": MODEL})
        self.assertEqual(warm.status, 200)
        result = await (await self.solve()).json()
        self.assertEqual(result["answer"], "2")
        self.assertTrue(result["warm_hit"])
        stream = await (await self.solve(True)).text()
        self.assertIn("event: delta", stream)
        self.assertIn("event: done", stream)
        self.assertEqual(self.calls.count("initialize"), 1)
        self.assertEqual(self.calls.count("thread/unsubscribe"), 2)
        self.assertTrue(all(t["ephemeral"] and t["sandbox"] == "read-only" for t in self.threads))
        self.assertEqual(self.last["threadId"], "2")
        self.assertEqual(self.last["effort"], "low")
        self.assertTrue(self.last["input"][1]["url"].startswith("data:image/png;base64,"))
        self.assertEqual(next(self.root.glob("*.txt")).read_text("utf8").count("【答案】"), 2)

    async def test_tool_interrupted_and_reconnect(self):
        self.mode = "tool"
        self.assertEqual((await self.solve()).status, 502)
        self.assertIn("turn/interrupt", self.calls)
        self.assertFalse(list(self.root.glob("*.txt")))
        self.mode = "ok"
        self.assertEqual((await self.solve()).status, 200)
        self.assertEqual(self.calls.count("initialize"), 2)

    async def test_effort_validation(self):
        ids = ["codex:demo:" + e for e in ("max", "ultra", "persistent")]
        cfg = replace(self.runner.cfg, allowed_models=tuple(ids))
        self.assertEqual([cfg.model_short_label(i) for i in ids], ["Codex最大", "Codex超强", "Codex持续"])
        with self.assertRaisesRegex(QuizError, "不支持所选推理强度"):
            await self.runner.codex.ensure_warm(ids[0])
        self.assertNotIn("turn/start", self.calls)
        self.assertTrue((await self.runner.ensure_warm(MODEL))["warm"])

    async def test_timeout(self):
        self.mode = "stall"
        engine = self.runner.codex
        engine.cfg = replace(engine.cfg, timeout_sec=0.3)
        with self.assertRaisesRegex(QuizError, "超时"):
            async for _ in engine.solve_stream(IMAGE, MODEL):
                pass
        self.assertFalse(engine.warm_status()["warm"])
        self.assertIn("turn/interrupt", self.calls)

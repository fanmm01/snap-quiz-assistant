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

    async def test_codex_uses_codex_max_turns_not_worker_max_turns(self):
        engine = self.runner.codex
        engine.cfg = replace(engine.cfg, worker_max_turns=1, codex_max_turns=5)
        for _ in range(3):
            res = await (await self.solve()).json()
            self.assertEqual(res["answer"], "2")
        # Should stay on the same single app-server connection across 3 turns
        self.assertEqual(self.calls.count("initialize"), 1)
        self.assertEqual(engine.warm_status()["max_turns"], 5)


class AgyStandbyHandoffTest(IsolatedAsyncioTestCase):
    async def test_double_buffered_standby_eliminates_rollover_cold_start(self):
        import asyncio
        import json
        import os
        import sys
        from agy_runner import AgyQuizRunner

        fake_script = r'''
import json, os, re, sys, time
time.sleep(0.08)
print(json.dumps({"event": "init", "init": {"model": "gemini-4-neon-medium"}}), flush=True)
pid = os.getpid()
turns = 0
for line in sys.stdin:
    msg = json.loads(line)
    content = msg["message"]["content"]
    m = re.search(r"\[ATTACHMENT FILES\]\s*\n-\s+(.+)", content)
    img_path = m.group(1).strip()
    turns += 1
    print(json.dumps({"event": "step_update", "step_update": {"step_type": "tool", "state": "DONE", "tool_name": "read_file", "tool_info": {"name": "read_file", "parameters": {"Path": img_path}}}}), flush=True)
    resp = f"【题目】PID {pid} T{turns}\n【答案】C\n【解析】ok"
    print(json.dumps({"event": "result", "result": {"status": "SUCCESS", "response": resp, "usage": {"input_tokens": 100 * turns, "output_tokens": 10 * turns, "total_tokens": 110 * turns}}}), flush=True)
'''
        with tempfile.TemporaryDirectory() as tmp:
            script_path = Path(tmp) / "fake_agy.py"
            script_path.write_text(fake_script, encoding="utf-8")
            cfg = replace(
                load_config(),
                agy_bin=sys.executable,
                agy_user="",
                agy_home=tmp,
                work_subdir="work",
                worker_max_turns=2,
            )
            runner = AgyQuizRunner(cfg)

            orig_spawn = runner._spawn_worker

            async def fake_spawn(model: str):
                work_root = os.path.join(cfg.agy_home, cfg.work_subdir)
                os.makedirs(work_root, exist_ok=True)
                work_dir = tempfile.mkdtemp(prefix="worker_", dir=work_root)
                proc = await asyncio.create_subprocess_exec(
                    sys.executable, str(script_path),
                    stdin=asyncio.subprocess.PIPE,
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.PIPE,
                    cwd=work_dir,
                )
                buf = bytearray()
                t = asyncio.create_task(proc.stderr.read())
                from agy_runner import _WarmAgyWorker
                return _WarmAgyWorker(model=model, work_dir=work_dir, proc=proc, stderr_buf=buf, stderr_task=t)

            runner._spawn_worker = fake_spawn  # type: ignore[method-assign]
            try:
                async def run_one():
                    res = None
                    async for ev in runner.solve_stream(IMAGE, "gemini-4-neon-medium"):
                        if ev["type"] == "result":
                            res = ev
                    assert res is not None
                    return res

                # Turn 1: cold start (worker_turn=1), schedules standby pre-warm because turn_no >= max_turns - 1 (1 >= 1)
                r1 = await run_one()
                self.assertFalse(r1["warm_hit"])
                self.assertEqual(r1["worker_turn"], 1)

                # Brief pause simulates user reading answer; standby finishes background init
                await asyncio.sleep(0.25)
                self.assertTrue(runner.warm_status()["standby_ready"])

                # Turn 2: reuses worker 1, hits max_turns=2, promotes already-initialized standby!
                r2 = await run_one()
                self.assertTrue(r2["warm_hit"])
                self.assertEqual(r2["worker_turn"], 2)

                # Turn 3 (the rollover turn!): MUST be warm_hit=True on a brand-new fresh worker (worker_turn=1, new PID)!
                r3 = await run_one()
                self.assertTrue(r3["warm_hit"])
                self.assertEqual(r3["worker_turn"], 1)
                self.assertNotEqual(r1["question"].split()[1], r3["question"].split()[1])
            finally:
                await runner.shutdown()

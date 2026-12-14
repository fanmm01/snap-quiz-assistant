"""Run with: python3 -m unittest discover -s server -v"""

from __future__ import annotations

import asyncio
import json
import os
import sys
import tempfile
from dataclasses import replace
from pathlib import Path
from unittest import IsolatedAsyncioTestCase, TestCase
from unittest.mock import patch

from aiohttp import FormData, web
from aiohttp.test_utils import TestClient, TestServer

from app import create_app
from config import load_config
from quiz_common import QuizError, evaluate_agy_tool_permission, parse_auto_click_block

CODEX_MODEL = "codex:demo:low"
AGY_MODEL = "gemini-4-neon-medium"
AGY_MODEL_2 = "gemini-4-neon-low"
AGY_MODEL_3 = "claude-sonnet-5-5-medium"
IMAGE = b"\x89PNG\r\n\x1a\n123456"
TEXT = "【题目】1+1=?\n【答案】2\n【解析】相加得 2"
FOLLOWUP_TEXT = "【答案】102\n【解析】在 2 的基础上加 100 得 102"


class PolicyGateTest(TestCase):
    def test_sandboxed_allows_and_blocks(self):
        with tempfile.TemporaryDirectory() as work:
            # Allowed local computation & workspace file ops
            ok, st, _ = evaluate_agy_tool_permission(
                "run_command", {"CommandLine": 'python3 -c "print(123*456)"'},
                work, allow_tools=True, calls_used=0, max_calls=6,
            )
            self.assertTrue(ok)
            self.assertEqual(st, "tool_running")

            ok, st, _ = evaluate_agy_tool_permission(
                "write_file", {"Path": os.path.join(work, "sol.py")},
                work, allow_tools=True, calls_used=1, max_calls=6,
            )
            self.assertTrue(ok)

            # Allowed normal public web search & public URL read
            ok, st, _ = evaluate_agy_tool_permission(
                "search_web", {"query": "Python timsort complexity"},
                work, allow_tools=True, calls_used=1, max_calls=6,
            )
            self.assertTrue(ok)
            self.assertEqual(st, "web_search")

            ok, st, _ = evaluate_agy_tool_permission(
                "read_url_content", {"Url": "https://docs.python.org/3/library/bisect.html"},
                work, allow_tools=True, calls_used=1, max_calls=6,
            )
            self.assertTrue(ok)
            self.assertEqual(st, "web_search")

            # Blocked: path traversal & host paths
            for bad_path in ("../secret.txt", "/etc/passwd", "/opt/snap-quiz-server/app.py"):
                ok, st, _ = evaluate_agy_tool_permission(
                    "read_file", {"Path": bad_path},
                    work, allow_tools=True, calls_used=0, max_calls=6,
                )
                self.assertFalse(ok, f"Should block {bad_path}")
                self.assertEqual(st, "path_blocked")

            # Blocked: SSRF URLs
            for bad_url in (
                "http://127.0.0.1:8000/api/bridge_push_text",
                "http://localhost:18765/health",
                "http://169.254.169.254/latest/meta-data",
                "http://10.0.0.5/admin",
                "http://192.168.1.1/",
                "file:///etc/passwd",
            ):
                ok, st, _ = evaluate_agy_tool_permission(
                    "read_url_content", {"Url": bad_url},
                    work, allow_tools=True, calls_used=0, max_calls=6,
                )
                self.assertFalse(ok, f"Should block {bad_url}")
                self.assertEqual(st, "ssrf_blocked")

            # Blocked: dangerous or host-reading shell commands
            for bad_cmd in (
                "cat /etc/passwd",
                "ls /opt/snap-quiz-server",
                "curl http://127.0.0.1:8000/health",
                "sudo id",
                "printenv",
                "python3 ../escape.py",
            ):
                ok, st, _ = evaluate_agy_tool_permission(
                    "run_command", {"CommandLine": bad_cmd},
                    work, allow_tools=True, calls_used=0, max_calls=6,
                )
                self.assertFalse(ok, f"Should block {bad_cmd}")
                self.assertEqual(st, "cmd_blocked")

            # Blocked: non-quiz tools
            for bad_tool in ("browser", "invoke_subagent", "swarm", "schedule", "mcp_foo"):
                ok, st, _ = evaluate_agy_tool_permission(
                    bad_tool, {}, work, allow_tools=True, calls_used=0, max_calls=6,
                )
                self.assertFalse(ok)
                self.assertEqual(st, "tool_blocked")

            # Budget limit
            ok, st, _ = evaluate_agy_tool_permission(
                "run_command", {"CommandLine": "python3 -c 'print(1)'"},
                work, allow_tools=True, calls_used=6, max_calls=6,
            )
            self.assertFalse(ok)
            self.assertEqual(st, "budget_exceeded")

            # Strict disabled mode blocks everything
            ok, st, _ = evaluate_agy_tool_permission(
                "search_web", {"query": "test"},
                work, allow_tools=False, calls_used=0, max_calls=6,
            )
            self.assertFalse(ok)
            self.assertEqual(st, "tools_disabled")

    def test_auto_click_block_parsing_and_stripping(self):
        raw = (
            "【题目】测试多选题\n"
            "【答案】A、C\n"
            "【解析】A 与 C 正确。\n\n"
            "【自动点击】\n"
            "```json\n"
            '{"coord_space":"norm_1000","options":[{"label":"A","x":500,"y":310},{"label":"C","x":500,"y":520}],'
            '"confirm_button":{"label":"确定","x":500,"y":810},'
            '"next_button":{"label":"下一题","x":760,"y":900},"can_continue":true,"note":""}\n'
            "```"
        )
        cleaned, plan = parse_auto_click_block(raw)
        self.assertNotIn("自动点击", cleaned)
        self.assertNotIn("coord_space", cleaned)
        self.assertIsNotNone(plan)
        assert plan is not None
        self.assertEqual(plan["coord_space"], "norm_1000")
        self.assertEqual(len(plan["options"]), 2)
        self.assertEqual(plan["options"][1]["label"], "C")
        self.assertEqual(plan["confirm_button"]["label"], "确定")
        self.assertEqual(plan["next_button"]["x"], 760.0)
        self.assertTrue(plan["can_continue"])


FAKE_AGY_ACP_SCRIPT = r'''
import json, sys, time
sys.stdin.reconfigure(encoding="utf-8")
sys.stdout.reconfigure(encoding="utf-8")

sessions = {}
sess_seq = 0
perm_seq = 0

def send(obj):
    sys.stdout.write(json.dumps(obj, ensure_ascii=False) + "\n")
    sys.stdout.flush()

for line in sys.stdin:
    line = line.strip()
    if not line:
        continue
    msg = json.loads(line)
    method = msg.get("method")
    rid = msg.get("id")
    params = msg.get("params") or {}

    if method == "initialize":
        send({
            "jsonrpc": "2.0",
            "id": rid,
            "result": {
                "protocolVersion": 1,
                "agentCapabilities": {
                    "promptCapabilities": {"image": True},
                    "sessionCapabilities": {"close": {}},
                },
            },
        })
    elif method == "session/new":
        sess_seq += 1
        sid = f"acp-s-{sess_seq}"
        sessions[sid] = {"model": "gemini-4-neon-medium", "turns": 0, "cwd": params.get("cwd", "")}
        send({
            "jsonrpc": "2.0",
            "id": rid,
            "result": {
                "sessionId": sid,
                "models": {
                    "currentModelId": "gemini-4-neon-medium",
                    "availableModels": [
                        {"modelId": "gemini-4-neon-medium"},
                        {"modelId": "gemini-4-neon-low"},
                        {"modelId": "claude-sonnet-5-5-medium"},
                    ],
                },
            },
        })
    elif method == "session/set_model":
        sid = params["sessionId"]
        sessions[sid]["model"] = params["modelId"]
        send({"jsonrpc": "2.0", "id": rid, "result": {}})
    elif method == "session/close":
        sessions.pop(params.get("sessionId"), None)
        send({"jsonrpc": "2.0", "id": rid, "result": {}})
    elif method == "session/cancel":
        pass
    elif method == "session/prompt":
        sid = params["sessionId"]
        st = sessions[sid]
        st["turns"] += 1
        prompt_items = params.get("prompt") or []
        text = " ".join(p.get("text", "") for p in prompt_items if p.get("type") == "text")
        img_count = sum(1 for p in prompt_items if p.get("type") == "image" and p.get("data"))
        has_img = img_count > 0

        if "TRIGGER_STALL" in text:
            # Wait for session/cancel notification then respond cancelled
            for nxt in sys.stdin:
                m2 = json.loads(nxt)
                if m2.get("method") == "session/cancel":
                    send({"jsonrpc": "2.0", "id": rid, "result": {"stopReason": "cancelled"}})
                    break
            continue

        if "TRIGGER_SAFE_TOOL" in text:
            perm_seq += 1
            send({
                "jsonrpc": "2.0",
                "method": "session/update",
                "params": {
                    "sessionId": sid,
                    "update": {
                        "sessionUpdate": "tool_call",
                        "toolCallId": f"tc_{perm_seq}",
                        "name": "run_command",
                        "args": {"CommandLine": "python3 -c 'print(42)'"},
                        "status": "in_progress",
                    },
                },
            })
            send({
                "jsonrpc": "2.0",
                "id": f"perm_{perm_seq}",
                "method": "session/request_permission",
                "params": {
                    "sessionId": sid,
                    "toolCall": {
                        "toolCallId": f"tc_{perm_seq}",
                        "name": "run_command",
                        "args": {"CommandLine": "python3 -c 'print(42)'"},
                    },
                    "options": [
                        {"optionId": "allow", "kind": "allow_once"},
                        {"optionId": "deny", "kind": "reject_once"},
                    ],
                },
            })
            resp_line = sys.stdin.readline()
            resp_obj = json.loads(resp_line)
            picked = ((resp_obj.get("result") or {}).get("outcome") or {}).get("optionId")
            ans = "42" if picked == "allow" else "DENIED"
            body = f"【题目】计算题\n【答案】{ans}\n【解析】tool_decision={picked}"
        elif "TRIGGER_BAD_CMD" in text:
            perm_seq += 1
            send({
                "jsonrpc": "2.0",
                "method": "session/update",
                "params": {
                    "sessionId": sid,
                    "update": {
                        "sessionUpdate": "tool_call",
                        "toolCallId": f"tc_{perm_seq}",
                        "name": "run_command",
                        "args": {"CommandLine": "cat /etc/passwd"},
                        "status": "in_progress",
                    },
                },
            })
            send({
                "jsonrpc": "2.0",
                "id": f"perm_{perm_seq}",
                "method": "session/request_permission",
                "params": {
                    "sessionId": sid,
                    "toolCall": {
                        "toolCallId": f"tc_{perm_seq}",
                        "name": "run_command",
                        "args": {"CommandLine": "cat /etc/passwd"},
                    },
                    "options": [
                        {"optionId": "allow", "kind": "allow_once"},
                        {"optionId": "deny", "kind": "reject_once"},
                    ],
                },
            })
            resp_line = sys.stdin.readline()
            resp_obj = json.loads(resp_line)
            picked = ((resp_obj.get("result") or {}).get("outcome") or {}).get("optionId")
            if picked == "deny" and "严格零工具" in text:
                # Wait for cancel
                nxt = sys.stdin.readline()
                send({"jsonrpc": "2.0", "id": rid, "result": {"stopReason": "cancelled"}})
                continue
            body = f"【题目】安全测试\n【答案】B\n【解析】被拒绝后改用纯推理 decision={picked}"
        elif "TRIGGER_SSRF" in text:
            perm_seq += 1
            send({
                "jsonrpc": "2.0",
                "method": "session/update",
                "params": {
                    "sessionId": sid,
                    "update": {
                        "sessionUpdate": "tool_call",
                        "toolCallId": f"tc_{perm_seq}",
                        "name": "read_url_content",
                        "args": {"Url": "http://127.0.0.1:8000/api/bridge_push_text"},
                        "status": "in_progress",
                    },
                },
            })
            nxt = sys.stdin.readline()
            send({"jsonrpc": "2.0", "id": rid, "result": {"stopReason": "cancelled"}})
            continue
        elif "TRIGGER_WEB_SEARCH" in text:
            perm_seq += 1
            send({
                "jsonrpc": "2.0",
                "method": "session/update",
                "params": {
                    "sessionId": sid,
                    "update": {
                        "sessionUpdate": "tool_call",
                        "toolCallId": f"tc_{perm_seq}",
                        "name": "search_web",
                        "args": {"query": "Python 3.13 release date"},
                        "status": "in_progress",
                    },
                },
            })
            body = "【题目】搜索题\n【答案】2024年10月\n【解析】通过联网搜索确认"
        elif "TRIGGER_SLOW" in text:
            time.sleep(0.9)
            body = "【题目】慢速深度推理题\n【答案】D\n【解析】后台续跑成功完成"
        elif "TRIGGER_AUTO_CLICK" in text:
            body = (
                "【题目】自动点击模拟题\n"
                "【答案】B\n"
                "【解析】B 正确\n\n"
                "【自动点击】\n"
                '{"coord_space":"norm_1000","options":[{"label":"B","x":500,"y":382}],'
                '"confirm_button":null,"next_button":{"label":"下一题","x":743,"y":894},"can_continue":true}'
            )
        else:
            body = (
                f"【题目】sid={sid} turn={st['turns']} model={st['model']} img={has_img} imgs={img_count}\n"
                f"【答案】T{st['turns']}\n"
                f"【解析】上下文正常 sid={sid} model={st['model']} imgs={img_count}"
            )

        send({
            "jsonrpc": "2.0",
            "method": "session/update",
            "params": {
                "sessionId": sid,
                "update": {
                    "sessionUpdate": "agent_message_chunk",
                    "content": {"type": "text", "text": body},
                },
            },
        })
        send({
            "jsonrpc": "2.0",
            "id": rid,
            "result": {
                "stopReason": "end_turn",
                "usage": {
                    "inputTokens": 120,
                    "outputTokens": 30,
                    "cachedReadTokens": 50 if st["turns"] > 1 else 0,
                    "thoughtTokens": 10,
                    "totalTokens": 150,
                },
            },
        })
'''


class DualEngineV13Test(IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.threads = []
        self.mode = "ok"
        self.calls = []
        self.turn_inputs = []
        self.bridge_pushes = []
        mock = web.Application()
        mock.router.add_get("/", self.fake_codex_server)
        mock.router.add_post("/api/bridge_push_text", self.fake_bridge_push)
        remote = TestServer(mock)
        await remote.start_server()
        self.addAsyncCleanup(remote.close)

        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)

        self.fake_acp_path = self.root / "fake_agy_acp.py"
        self.fake_acp_path.write_text(FAKE_AGY_ACP_SCRIPT, encoding="utf-8")

        with patch.dict(
            "os.environ",
            {
                "SNAPQUIZ_CODEX_MODELS": "demo:low,demo:high",
                "SNAPQUIZ_TOOL_POLICY": "sandboxed",
            },
            clear=True,
        ):
            cfg = replace(
                load_config(),
                records_dir=str(self.root / "records"),
                updates_dir=str(self.root / "updates"),
                agy_home=str(self.root / "agy_home"),
                agy_user="",
                codex_url=str(remote.make_url("/").with_scheme("ws")),
                logai_base_url=str(remote.make_url("/")).rstrip("/"),
            )

        app = create_app(cfg)
        self.runner = app["runner"]
        self.runner.agy._build_acp_command = lambda: [sys.executable, str(self.fake_acp_path)]
        self.client = TestClient(TestServer(app))
        await self.client.start_server()
        self.addAsyncCleanup(self.client.close)

    async def fake_bridge_push(self, request):
        body = await request.json()
        self.bridge_pushes.append(body)
        return web.json_response(
            {
                "status": "ok",
                "ref": f"@file:{body.get('file_id', 'x')}",
                "short_ref": "@1",
                "name": body.get("name", "snapquiz.txt"),
                "text_chars": len(body.get("content", "")),
            }
        )

    async def fake_codex_server(self, request):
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
                result = {
                    "data": [
                        {
                            "id": "demo",
                            "model": "demo",
                            "inputModalities": ["image"],
                            "supportedReasoningEfforts": [
                                {"reasoningEffort": "low"},
                                {"reasoningEffort": "high"},
                            ],
                        }
                    ]
                }
            elif method == "thread/start":
                self.threads.append(p)
                sb_type = "workspaceWrite" if p.get("sandbox") == "workspace-write" else "readOnly"
                result = {
                    "thread": {"id": str(len(self.threads))},
                    "sandbox": {"type": sb_type, "networkAccess": False},
                    "approvalPolicy": "never",
                }
            elif method == "turn/start":
                self.last = p
                self.turn_inputs.append(p)
                result = {"turn": {"id": f"t{len(self.turn_inputs)}"}}
            await ws.send_json({"id": req["id"], "result": result})

            if method == "turn/start":
                tid_turn = result["turn"]["id"]

                async def event(name, **args):
                    await ws.send_json({"method": name, "params": {"threadId": p["threadId"], **args}})

                if self.mode == "tool":
                    await event("item/started", item={"type": "commandExecution"})
                    await event("item/agentMessage/delta", delta=TEXT)
                    await event("turn/completed", turn={"id": tid_turn, "status": "completed"})
                elif self.mode == "mcp_bad":
                    await event("item/started", item={"type": "mcpToolCall"})
                elif self.mode == "web_search":
                    await event("item/started", item={"type": "webSearch"})
                    await event("item/agentMessage/delta", delta=TEXT)
                    await event("turn/completed", turn={"id": tid_turn, "status": "completed"})
                elif self.mode == "stall":
                    pass
                else:
                    body = FOLLOWUP_TEXT if len(self.turn_inputs) > 1 and "追问" in p["input"][0]["text"] else TEXT
                    await event("item/agentMessage/delta", delta=body)
                    await event("turn/completed", turn={"id": tid_turn, "status": "completed"})
        return ws

    async def solve(
        self,
        *,
        image: bytes | None = IMAGE,
        images: list[bytes] | None = None,
        model: str = CODEX_MODEL,
        stream: bool = False,
        session_id: str = "",
        followup_text: str = "",
        close_session_id: str = "",
        extra_prompt: str = "",
        allow_tools: str | None = None,
        auto_click: str | None = None,
        continue_on_timeout: str | None = None,
    ):
        data = FormData()
        if images is not None:
            for idx, img_b in enumerate(images, start=1):
                data.add_field("image", img_b, filename=f"page_{idx}.png")
        elif image is not None:
            data.add_field("image", image, filename="test.png")
        data.add_field("model", model)
        data.add_field("stream", "1" if stream else "0")
        if session_id:
            data.add_field("session_id", session_id)
        if followup_text:
            data.add_field("followup_text", followup_text)
        if close_session_id:
            data.add_field("close_session_id", close_session_id)
        if extra_prompt:
            data.add_field("extra_prompt", extra_prompt)
        if allow_tools is not None:
            data.add_field("allow_tools", allow_tools)
        if auto_click is not None:
            data.add_field("auto_click", auto_click)
        if continue_on_timeout is not None:
            data.add_field("continue_on_timeout", continue_on_timeout)
        return await self.client.post("/api/solve", data=data)

    async def test_codex_sandboxed_tools_web_search_and_followup(self):
        # Turn 1 with sandboxed tool execution + web search allowed
        self.mode = "tool"
        r1 = await (await self.solve(model=CODEX_MODEL)).json()
        self.assertEqual(r1["answer"], "2")
        self.assertEqual(r1["tool_calls_used"], 1)
        self.assertTrue(r1["session_id"])
        self.assertEqual(r1["turn_index"], 1)
        self.assertEqual(self.threads[-1]["sandbox"], "workspace-write")
        self.assertEqual(self.threads[-1]["config"]["web_search"], "live")
        self.assertTrue(self.threads[-1]["config"]["features.shell_tool"])

        # Turn 2: text-only follow-up on SAME Codex thread (switching effort low -> high!)
        self.mode = "ok"
        r2 = await (
            await self.solve(
                image=None,
                model="codex:demo:high",
                session_id=r1["session_id"],
                followup_text="再加 100 是多少？",
            )
        ).json()
        self.assertEqual(r2["status"], "ok")
        self.assertTrue(r2["is_followup"])
        self.assertEqual(r2["turn_index"], 2)
        self.assertEqual(r2["answer"], "102")
        # Must reuse the exact same threadId ("1") without starting a second thread!
        self.assertEqual(len(self.threads), 1)
        self.assertEqual(self.last["threadId"], "1")
        self.assertEqual(self.last["effort"], "high")
        self.assertEqual(len(self.last["input"]), 1)  # text-only

        # Turn 3: screenshot supplement follow-up on SAME thread
        self.mode = "web_search"
        r3 = await (
            await self.solve(
                image=IMAGE,
                model=CODEX_MODEL,
                session_id=r1["session_id"],
            )
        ).json()
        self.assertEqual(r3["turn_index"], 3)
        self.assertEqual(r3["tool_calls_used"], 1)
        self.assertEqual(len(self.threads), 1)

        # Verify local archive AND mock logai Bridge upsert grouped Turn 1 + Follow-up 1 + Follow-up 2
        rec_file = next((self.root / "records").glob("*.txt"))
        content = rec_file.read_text("utf-8")
        self.assertIn("## 第 1 题", content)
        self.assertIn("### 追问 1（文字追问）", content)
        self.assertIn("再加 100 是多少？", content)
        self.assertIn("### 追问 2（截屏补充）", content)
        self.assertEqual(len(self.bridge_pushes), 3)
        self.assertEqual(self.bridge_pushes[-1]["mode"], "upsert")
        self.assertEqual(self.bridge_pushes[0]["file_id"], self.bridge_pushes[-1]["file_id"])
        self.assertIn("### 追问 2（截屏补充）", self.bridge_pushes[-1]["content"])

        # Explicit session close must unsubscribe the thread
        close_resp = await (await self.client.post("/api/session/close", json={"session_id": r1["session_id"]})).json()
        self.assertTrue(close_resp["closed"])
        self.assertEqual(self.calls.count("thread/unsubscribe"), 1)

    async def test_codex_strict_zero_tool_and_mcp_block(self):
        # When allow_tools=0, Codex uses read-only and blocks commandExecution
        self.mode = "tool"
        resp = await self.solve(model=CODEX_MODEL, allow_tools="0")
        self.assertEqual(resp.status, 502)
        self.assertEqual(self.threads[-1]["sandbox"], "read-only")
        self.assertIn("turn/interrupt", self.calls)

        # Even in sandboxed mode, mcpToolCall is ALWAYS rejected
        self.mode = "mcp_bad"
        resp2 = await self.solve(model=CODEX_MODEL, allow_tools="1")
        self.assertEqual(resp2.status, 502)

    async def test_agy_acp_multimodel_followup_tools_and_cross_engine(self):
        # Warmup agy acp once
        warm = await self.client.post("/api/warmup", json={"model": AGY_MODEL})
        self.assertEqual(warm.status, 200)

        # Q1 on Neon Medium (inline base64 image, warm_hit=True)
        r1 = await (await self.solve(model=AGY_MODEL)).json()
        self.assertEqual(r1["status"], "ok")
        self.assertTrue(r1["warm_hit"])
        self.assertEqual(r1["turn_index"], 1)
        self.assertIn("img=True", r1["question"])
        sid1 = r1["session_id"]
        self.assertTrue(sid1)

        # Follow-up 1 (text-only) switching agy model in-process to Neon Low
        r2 = await (
            await self.solve(
                image=None,
                model=AGY_MODEL_2,
                session_id=sid1,
                followup_text="详细解释第 2 步",
            )
        ).json()
        self.assertEqual(r2["status"], "ok")
        self.assertTrue(r2["is_followup"])
        self.assertEqual(r2["turn_index"], 2)
        # Same ACP sessionId reused!
        self.assertIn("sid=acp-s-2", r2["question"])  # probe was s-1, Q1 was s-2
        self.assertIn("turn=2", r2["question"])
        self.assertIn(f"model={AGY_MODEL_2}", r2["question"])
        self.assertIn("img=False", r2["question"])

        # Follow-up 2 (cross-engine switch: agy -> Codex!) should seamlessly carry prior context
        self.mode = "ok"
        r3 = await (
            await self.solve(
                image=None,
                model=CODEX_MODEL,
                session_id=sid1,
                followup_text="换 Codex 再核对一次",
            )
        ).json()
        self.assertEqual(r3["status"], "ok")
        self.assertEqual(r3["turn_index"], 3)
        self.assertIn("前序题目与对话上下文", self.last["input"][0]["text"])

        # Q2 on Claude Sonnet (passing close_session_id to release old session) -> fresh ACP session s-3!
        r4 = await (
            await self.solve(
                model=AGY_MODEL_3,
                close_session_id=sid1,
            )
        ).json()
        self.assertEqual(r4["status"], "ok")
        self.assertEqual(r4["turn_index"], 1)
        self.assertIn("sid=acp-s-3", r4["question"])
        self.assertIn(f"model={AGY_MODEL_3}", r4["question"])

    async def test_agy_acp_sandbox_tool_allow_graceful_deny_and_ssrf_block(self):
        # 1. Safe python3 calculation allowed
        r_ok = await (await self.solve(model=AGY_MODEL, extra_prompt="TRIGGER_SAFE_TOOL")).json()
        self.assertEqual(r_ok["status"], "ok")
        self.assertEqual(r_ok["answer"], "42")
        self.assertEqual(r_ok["tool_calls_used"], 1)

        # 2. Normal public web search allowed
        r_ws = await (await self.solve(model=AGY_MODEL, extra_prompt="TRIGGER_WEB_SEARCH")).json()
        self.assertEqual(r_ws["status"], "ok")
        self.assertEqual(r_ws["tool_calls_used"], 1)

        # 3. Dangerous shell command in sandboxed mode gets graceful 'deny' so model still answers
        r_deny = await (await self.solve(model=AGY_MODEL, extra_prompt="TRIGGER_BAD_CMD")).json()
        self.assertEqual(r_deny["status"], "ok")
        self.assertIn("decision=deny", r_deny["explanation"])
        self.assertEqual(r_deny["tool_calls_used"], 0)

        # 4. SSRF read_url_content to 127.0.0.1 is immediately aborted (HTTP 502)
        resp_ssrf = await self.solve(model=AGY_MODEL, extra_prompt="TRIGGER_SSRF")
        self.assertEqual(resp_ssrf.status, 502)
        # Subsequent normal question still works on the warm process!
        r_after = await (await self.solve(model=AGY_MODEL)).json()
        self.assertEqual(r_after["status"], "ok")

    async def test_agy_acp_timeout_cancel_and_recover(self):
        self.runner.agy.cfg = replace(self.runner.agy.cfg, timeout_sec=0.4)
        resp = await self.solve(model=AGY_MODEL, extra_prompt="TRIGGER_STALL")
        self.assertEqual(resp.status, 502)
        # Restore normal timeout; process should recover cleanly
        self.runner.agy.cfg = replace(self.runner.agy.cfg, timeout_sec=30)
        r_ok = await (await self.solve(model=AGY_MODEL)).json()
        self.assertEqual(r_ok["status"], "ok")

    async def test_multi_image_scroll_capture_both_engines_and_limit(self):
        # 1. agy acp 3-page scrolling screenshot initial question
        r1 = await (await self.solve(images=[IMAGE, IMAGE, IMAGE], model=AGY_MODEL)).json()
        self.assertEqual(r1["status"], "ok")
        self.assertIn("imgs=3", r1["question"])
        sid = r1["session_id"]

        # 2. agy acp 2-page scrolling screenshot + text follow-up
        r2 = await (
            await self.solve(
                images=[IMAGE, IMAGE],
                model=AGY_MODEL,
                session_id=sid,
                followup_text="合并这两页补充代码再分析",
            )
        ).json()
        self.assertEqual(r2["status"], "ok")
        self.assertEqual(r2["turn_index"], 2)
        self.assertIn("imgs=2", r2["explanation"])
        self.assertIn("文字+滚屏追问(2页)", self.bridge_pushes[-1]["content"])

        # 3. Codex 3-page scrolling screenshot initial question
        self.mode = "ok"
        r3 = await (await self.solve(images=[IMAGE, IMAGE, IMAGE], model=CODEX_MODEL)).json()
        self.assertEqual(r3["status"], "ok")
        codex_imgs = [item for item in self.last["input"] if item.get("type") == "image"]
        self.assertEqual(len(codex_imgs), 3)
        self.assertIn("连续滚动截取", self.last["input"][0]["text"])

        # 4. Ultra-long multi-page question (> 8 pages, e.g. 15 pages) succeeds by default (max_images_per_turn=0)
        r_long = await (await self.solve(images=[IMAGE] * 15, model=AGY_MODEL)).json()
        self.assertEqual(r_long["status"], "ok")
        self.assertIn("imgs=15", r_long["question"])

        # 5. Optional explicit server-side positive cap still returns HTTP 400 when configured
        orig_cfg = self.client.app["cfg"]
        self.client.app["cfg"] = replace(orig_cfg, max_images_per_turn=4)
        try:
            too_many = await self.solve(images=[IMAGE] * 5, model=AGY_MODEL)
            self.assertEqual(too_many.status, 400)
        finally:
            self.client.app["cfg"] = orig_cfg

    async def test_auto_click_end_to_end_and_clean_bridge(self):
        r = await (
            await self.solve(
                model=AGY_MODEL,
                extra_prompt="TRIGGER_AUTO_CLICK",
                auto_click="1",
            )
        ).json()
        self.assertEqual(r["status"], "ok")
        self.assertEqual(r["answer"], "B")
        self.assertNotIn("coord_space", r["explanation"])
        self.assertNotIn("coord_space", self.bridge_pushes[-1]["content"])
        ac = r["auto_click"]
        self.assertIsNotNone(ac)
        self.assertEqual(ac["options"][0]["x"], 500.0)
        self.assertEqual(ac["next_button"]["y"], 894.0)

    def test_auto_click_multipage_prompt_and_page_field(self):
        from quiz_common import auto_click_instructions, parse_auto_click_block

        inst = auto_click_instructions(1080, 2400, image_count=3)
        self.assertIn('"page":3', inst)
        self.assertIn('"page":0', inst)
        self.assertIn("当前屏幕正停留在第 3 张", inst)

        raw = (
            "【题目】多页长题干\n【答案】A, D\n【解析】跨页选择。\n"
            "【自动点击】\n"
            '{"coord_space":"norm_1000","options":[{"label":"A","x":480,"y":720,"page":1},{"label":"D","x":490,"y":610,"page":18}],'
            '"confirm_button":null,"next_button":{"label":"下一题","x":750,"y":910,"page":0},"can_continue":true,"note":""}'
        )
        cleaned, ac = parse_auto_click_block(raw)
        self.assertNotIn("coord_space", cleaned)
        self.assertIsNotNone(ac)
        self.assertEqual(ac["options"][0]["page"], 1)
        self.assertEqual(ac["options"][1]["page"], 18)
        self.assertEqual(ac["next_button"]["page"], 0)

    async def test_timeout_background_continue_disconnect_poll_and_overflow(self):
        orig_app_cfg = self.client.app["cfg"]
        orig_agy_cfg = self.runner.agy.cfg
        orig_runner_cfg = self.runner.cfg
        fast_cfg = replace(orig_app_cfg, timeout_sec=0.35, bg_hard_timeout_sec=10, max_bg_overflow_per_engine=1)
        self.client.app["cfg"] = fast_cfg
        self.runner.cfg = fast_cfg
        self.runner.agy.cfg = fast_cfg

        async def read_sse_events(resp, stop_after_event: str | None = None):
            events = []
            cur_ev = ""
            async for raw_line in resp.content:
                line = raw_line.decode("utf-8", errors="replace").strip()
                if not line or line.startswith(":"):
                    continue
                if line.startswith("event:"):
                    cur_ev = line[6:].strip()
                elif line.startswith("data:"):
                    payload = json.loads(line[5:].strip())
                    events.append((cur_ev, payload))
                    if stop_after_event and cur_ev == stop_after_event:
                        break
            return events

        try:
            # 1. Toggle OFF (continue_on_timeout=0): hard timeout at 0.35s returns SSE error
            resp_off = await self.solve(model=AGY_MODEL, stream=True, extra_prompt="TRIGGER_SLOW", continue_on_timeout="0")
            evs_off = await read_sse_events(resp_off)
            names_off = [e[0] for e in evs_off]
            self.assertIn("error", names_off)
            self.assertNotIn("done", names_off)

            # 2. Toggle ON (continue_on_timeout=1), user stays without retry -> task -> soft_timeout -> done + Bridge archive
            pushes_before = len(self.bridge_pushes)
            resp_stay = await self.solve(model=AGY_MODEL, stream=True, extra_prompt="TRIGGER_SLOW", continue_on_timeout="1")
            evs_stay = await read_sse_events(resp_stay)
            names_stay = [e[0] for e in evs_stay]
            self.assertIn("task", names_stay)
            self.assertIn("soft_timeout", names_stay)
            self.assertIn("done", names_stay)
            done_payload = next(p for n, p in evs_stay if n == "done")
            self.assertEqual(done_payload["answer"], "D")
            self.assertEqual(len(self.bridge_pushes), pushes_before + 1)

            # 3. Toggle ON, client disconnects right after soft_timeout (user clicked Retry / Next on SAME engine!)
            pushes_before = len(self.bridge_pushes)
            resp_detach = await self.solve(model=AGY_MODEL, stream=True, extra_prompt="TRIGGER_SLOW", continue_on_timeout="1")
            evs_partial = await read_sse_events(resp_detach, stop_after_event="soft_timeout")
            task_id = next(p["task_id"] for n, p in evs_partial if n == "task")
            self.assertIn("soft_timeout", [e[0] for e in evs_partial])
            resp_detach.close()  # simulate client disconnect / detach!

            # Immediately run a fast retry/next question on the SAME agy engine -> overflow worker handles it without blocking!
            r_fast = await (await self.solve(model=AGY_MODEL, stream=False)).json()
            self.assertEqual(r_fast["status"], "ok")
            self.assertEqual(r_fast["answer"], "T1")

            # Poll GET /api/solve/task/{task_id} until background slow task finishes
            final_snap = None
            for _ in range(30):
                poll = await self.client.get(f"/api/solve/task/{task_id}")
                self.assertEqual(poll.status, 200)
                snap = await poll.json()
                if snap["status"] == "done":
                    final_snap = snap
                    break
                await asyncio.sleep(0.1)
            self.assertIsNotNone(final_snap, "Detached background task did not complete!")
            assert final_snap is not None
            self.assertEqual(final_snap["result"]["answer"], "D")
            # Both foreground fast retry AND detached slow task archived to Bridge!
            self.assertEqual(len(self.bridge_pushes), pushes_before + 2)

            # 4. v1.5.5 disk persistence: fresh SolveTaskManager (simulating eviction / restart after Doze sleep)
            #    still recovers the completed task snapshot from records/tasks/{task_id}.json!
            from solve_tasks import SolveTaskManager

            restarted_mgr = SolveTaskManager(persist_dir=str(self.root / "records" / "tasks"))
            recovered = restarted_mgr.get_snapshot(task_id)
            self.assertIsNotNone(recovered, "Disk-persisted task must survive RAM eviction / restart!")
            assert recovered is not None
            self.assertEqual(recovered["status"], "done")
            self.assertEqual(recovered["result"]["answer"], "D")
        finally:
            self.client.app["cfg"] = orig_app_cfg
            self.runner.cfg = orig_runner_cfg
            self.runner.agy.cfg = orig_agy_cfg

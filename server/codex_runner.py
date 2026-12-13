"""One serialized Codex App Server connection supporting multi-turn threads and sandboxed tools."""
from __future__ import annotations

import asyncio
import base64
import json
import os
import shutil
import tempfile
import time
from collections import deque
from contextlib import suppress
from typing import Any, AsyncIterator, Dict, List, Optional

import aiohttp

from agy_runner import _kill_process_group
from config import ServerConfig, codex_spec
from quiz_common import (
    QuizError,
    SessionExpiredError,
    _SAFE_PROXY_ENV_KEYS,
    answer_instructions,
    detect_image_ext,
    image_mime_type,
    parse_auto_click_block,
    parse_quiz_sections,
    tool_boundary_instructions,
)


def _codex_restrictions(allow_tools: bool) -> Dict[str, Any]:
    if allow_tools:
        return {
            "features.shell_tool": True,
            "features.apps": False,
            "features.plugins": False,
            "features.hooks": False,
            "features.multi_agent": False,
            "web_search": "live",
            "mcp_servers": {},
        }
    return {
        "features.shell_tool": False,
        "features.apps": False,
        "features.plugins": False,
        "features.hooks": False,
        "features.multi_agent": False,
        "web_search": "disabled",
        "mcp_servers": {},
    }


_PASSIVE_ITEM_TYPES = frozenset({"agentMessage", "userMessage", "reasoning", "plan"})
_SANDBOX_TOOL_ITEM_TYPES = frozenset({"commandExecution", "fileChange", "webSearch"})


class CodexQuizRunner:
    def __init__(self, cfg: ServerConfig):
        self.cfg = cfg
        self.lock = asyncio.Lock()
        self.proc = self.session = self.ws = self.work = self.timer = None
        self.model: Optional[str] = None
        self.turns = self.seq = 0
        self.pending: deque = deque()
        # Maps open threadId -> isolated per-question work_dir (or None for remote WS)
        self.open_threads: Dict[str, Optional[str]] = {}

    def warm_status(self) -> Dict[str, Any]:
        alive = (self.ws is not None and not self.ws.closed) or (
            self.proc is not None and self.proc.returncode is None
        )
        ready = alive and self.model is not None
        return {
            "warm": ready,
            "initialized": ready,
            "model": self.model if ready else None,
            "turns_completed": self.turns,
            "max_turns": self.cfg.codex_max_turns,
            "open_sessions": len(self.open_threads),
        }

    def _get_codex_uid_gid(self) -> Optional[tuple[int, int]]:
        if os.name != "posix" or not self.cfg.codex_user:
            return None
        import pwd

        account = pwd.getpwnam(self.cfg.codex_user)
        if not account.pw_uid or os.geteuid() not in (0, account.pw_uid):
            raise QuizError("请配置独立的非 root Codex 用户")
        return account.pw_uid, account.pw_gid

    def _create_session_work_dir(self) -> Optional[str]:
        if self.cfg.codex_url:
            return None
        work_dir = tempfile.mkdtemp(prefix="snapquiz_codex_")
        ug = self._get_codex_uid_gid()
        if ug and os.geteuid() == 0:
            os.chown(work_dir, ug[0], ug[1])
        if os.name == "posix":
            with suppress(OSError):
                os.chmod(work_dir, 0o700)
        return work_dir

    def _cleanup_work_dir(self, work_dir: Optional[str]) -> None:
        if work_dir and os.path.isdir(work_dir):
            shutil.rmtree(work_dir, ignore_errors=True)

    async def _connect(self) -> None:
        cfg = self.cfg
        if cfg.codex_url:
            headers = {"Authorization": "Bearer " + cfg.codex_token} if cfg.codex_token else {}
            self.session = aiohttp.ClientSession()
            self.ws = await self.session.ws_connect(
                cfg.codex_url,
                headers=headers,
                max_msg_size=max(cfg.max_total_image_bytes * 2, cfg.max_image_bytes * 2) + 4194304,
            )
        else:
            opts: Dict[str, Any] = {}
            env = {k: os.environ[k] for k in (*_SAFE_PROXY_ENV_KEYS, "SystemRoot") if k in os.environ}
            env.update(
                HOME=cfg.codex_home,
                USER=cfg.codex_user,
                LANG="C.UTF-8",
                PATH="/usr/local/bin:/usr/bin:/bin",
            )
            self.work = tempfile.TemporaryDirectory(prefix="snapquiz_")
            if os.name == "posix":
                ug = self._get_codex_uid_gid()
                if ug and os.geteuid() == 0:
                    os.chown(self.work.name, ug[0], ug[1])
                    os.chmod(self.work.name, 0o700)
                    opts.update(user=ug[0], group=ug[1], extra_groups=[])
                opts["start_new_session"] = True
            else:
                env["CODEX_HOME"] = os.path.join(cfg.codex_home, ".codex")
            self.proc = await asyncio.create_subprocess_exec(
                cfg.codex_bin,
                "app-server",
                cwd=self.work.name,
                env=env,
                stdin=asyncio.subprocess.PIPE,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.DEVNULL,
                limit=max(cfg.max_total_image_bytes * 2, cfg.max_image_bytes * 2) + 4194304,
                **opts,
            )
        await self._rpc("initialize", {"clientInfo": {"name": "snapquiz", "version": "1.3.0"}})
        await self._send({"method": "initialized"})
        account = await self._rpc("account/read", {"refreshToken": False})
        if account.get("requiresOpenaiAuth") and not account.get("account"):
            raise QuizError("远端 Codex 尚未登录，请先使用服务账号登录")

    async def _send(self, msg: Dict[str, Any]) -> None:
        if self.ws is not None:
            await self.ws.send_json(msg)
        else:
            self.proc.stdin.write((json.dumps(msg) + "\n").encode())
            await self.proc.stdin.drain()

    async def _read(self) -> Dict[str, Any]:
        if self.ws is not None:
            msg = await self.ws.receive_json()
        else:
            line = await self.proc.stdout.readline()
            if not line:
                raise QuizError("Codex 进程退出，请检查版本和服务账号")
            msg = json.loads(line)
        if "method" in msg and "id" in msg:
            await self._send({"id": msg["id"], "error": {"code": -32601, "message": "Denied"}})
            raise QuizError("已拒绝 Codex 的额外权限或工具请求")
        return msg

    async def _rpc(self, method: str, params: Dict[str, Any]) -> Dict[str, Any]:
        self.seq += 1
        await self._send({"id": self.seq, "method": method, "params": params})
        while True:
            msg = await self._read()
            if msg.get("id") == self.seq:
                if "error" in msg:
                    raise QuizError(f"Codex {method} 失败，请检查登录、模型和协议版本")
                return msg["result"]
            if method == "turn/start":
                self.pending.append(msg)

    async def _close(self) -> None:
        if self.timer:
            self.timer.cancel()
            self.timer = None
        self.pending.clear()
        self.model = None
        self.turns = 0
        old_wds = [wd for wd in self.open_threads.values() if wd]
        self.open_threads.clear()

        if self.ws is not None:
            with suppress(Exception):
                await asyncio.wait_for(self.ws.close(), 1)
        if self.session:
            await self.session.close()
            self.session = self.ws = None
        if self.proc:
            if self.proc.stdin:
                self.proc.stdin.close()
            with suppress(TimeoutError):
                await asyncio.wait_for(self.proc.wait(), 1)
            if os.name == "posix":
                await _kill_process_group(self.proc)
            elif self.proc.returncode is None:
                self.proc.kill()
                await self.proc.wait()
            self.proc = None
        for wd in old_wds:
            self._cleanup_work_dir(wd)
        if self.work:
            self.work.cleanup()
            self.work = None

    async def shutdown(self) -> None:
        async with self.lock:
            await self._close()

    def _schedule_idle(self) -> None:
        if self.timer:
            self.timer.cancel()
        self.timer = asyncio.get_running_loop().call_later(
            self.cfg.worker_idle_sec,
            lambda: asyncio.create_task(self.shutdown()),
        )

    async def _prepare(self, model: str, *, allow_rollover: bool = True) -> None:
        if self.timer:
            self.timer.cancel()
        need_reconnect = (not self.warm_status()["warm"]) or (
            allow_rollover and self.turns >= self.cfg.codex_max_turns and not self.open_threads
        )
        if need_reconnect:
            await self._close()
            await self._connect()
        if self.model != model:
            name, effort = codex_spec(model)
            cursor = None
            while True:
                page = await self._rpc("model/list", {"cursor": cursor})
                match = next((m for m in page["data"] if name in (m["id"], m["model"])), None)
                cursor = page.get("nextCursor")
                if match or not cursor:
                    break
            if not match or "image" not in match.get("inputModalities", ["image"]):
                raise QuizError("Codex 模型不可用或不支持图片，请检查账号和模型配置")
            if effort and effort not in [e["reasoningEffort"] for e in match["supportedReasoningEfforts"]]:
                raise QuizError("Codex 模型不支持所选推理强度")
            self.model = model

    async def ensure_warm(self, model: str) -> Dict[str, Any]:
        async with self.lock:
            try:
                async with asyncio.timeout(15):
                    await self._prepare(model)
                    self._schedule_idle()
                    return self.warm_status()
            except QuizError:
                await self._close()
                raise
            except Exception as exc:
                await self._close()
                raise QuizError("Codex 连接失败，请检查服务配置和登录状态") from exc

    async def close_session(self, native_session_id: Optional[str], work_dir: Optional[str] = None) -> None:
        async with self.lock:
            tracked_wd = self.open_threads.pop(native_session_id, None) if native_session_id else None
            if native_session_id and self.warm_status()["warm"]:
                with suppress(Exception):
                    async with asyncio.timeout(3):
                        await self._rpc("thread/unsubscribe", {"threadId": native_session_id})
            self._cleanup_work_dir(work_dir or tracked_wd)
            if self.warm_status()["warm"]:
                self._schedule_idle()

    async def solve_turn_stream(
        self,
        *,
        model: str,
        prompt_text: str,
        image_bytes: Optional[bytes] = None,
        images: Optional[List[bytes]] = None,
        native_session_id: Optional[str] = None,
        work_dir: Optional[str] = None,
        allow_tools: bool = True,
        keep_session_open: bool = True,
        turn_timeout_sec: Optional[float] = None,
    ) -> AsyncIterator[Dict[str, Any]]:
        raw_images: List[bytes] = list(images) if images is not None else ([image_bytes] if image_bytes else [])
        image_items: List[Dict[str, Any]] = []
        for raw_img in raw_images:
            ext = detect_image_ext(raw_img)
            mime = image_mime_type(ext)
            b64 = base64.b64encode(raw_img).decode("ascii")
            image_items.append({"type": "image", "url": f"data:{mime};base64,{b64}"})

        name, effort = codex_spec(model)
        eff_allow_tools = bool(allow_tools) and (self.cfg.tool_policy == "sandboxed")
        yield {"type": "status", "stage": "queued", "message": f"正在准备 Codex（{name}）…"}

        async with self.lock:
            started = time.monotonic()
            thread: Optional[str] = None
            sess_work_dir: Optional[str] = None
            created_new_thread = False
            turn: Optional[str] = None
            success = False
            session_expired = False

            effective_timeout = float(turn_timeout_sec) if (turn_timeout_sec and turn_timeout_sec > 0) else float(self.cfg.timeout_sec)
            try:
                async with asyncio.timeout(effective_timeout):
                    if native_session_id is not None:
                        if not self.warm_status()["warm"] or native_session_id not in self.open_threads:
                            raise SessionExpiredError("原有 Codex 会话已过期，正在无感续接上下文…")
                        warm = True
                        await self._prepare(model, allow_rollover=False)
                        thread = native_session_id
                        sess_work_dir = work_dir or self.open_threads[thread]
                    else:
                        warm = self.warm_status()["warm"] and (
                            self.turns < self.cfg.codex_max_turns or bool(self.open_threads)
                        )
                        await self._prepare(model, allow_rollover=True)
                        sess_work_dir = self._create_session_work_dir() if eff_allow_tools else None
                        created_new_thread = True
                        start_params: Dict[str, Any] = {
                            "ephemeral": True,
                            "model": name,
                            "approvalPolicy": "never",
                            "sandbox": "workspace-write" if eff_allow_tools else "read-only",
                            "config": _codex_restrictions(eff_allow_tools),
                            "developerInstructions": tool_boundary_instructions(eff_allow_tools),
                        }
                        if sess_work_dir:
                            start_params["cwd"] = sess_work_dir
                        info = await self._rpc("thread/start", start_params)
                        thread = info["thread"]["id"]
                        sb = info.get("sandbox") or {}
                        if eff_allow_tools:
                            if (
                                sb.get("type") != "workspaceWrite"
                                or sb.get("networkAccess", False) is not False
                                or info.get("approvalPolicy") != "never"
                            ):
                                raise QuizError("Codex 未启用要求的隔离无网命令沙箱")
                        else:
                            if sb.get("type") != "readOnly" or info.get("approvalPolicy") != "never":
                                raise QuizError("Codex 未启用要求的只读沙箱")
                        self.open_threads[thread] = sess_work_dir

                    if len(image_items) > 1:
                        yield {
                            "type": "status",
                            "stage": "reading_image",
                            "message": f"Codex 正在识别 {len(image_items)} 页连续截图（{name}）…",
                        }
                    elif len(image_items) == 1:
                        yield {"type": "status", "stage": "reading_image", "message": f"Codex 正在识别截图（{name}）…"}
                    else:
                        yield {"type": "status", "stage": "thinking", "message": f"Codex 正在分析追问（{name}）…"}

                    inputs: List[Dict[str, Any]] = [{"type": "text", "text": prompt_text}]
                    inputs.extend(image_items)

                    params: Dict[str, Any] = {"threadId": thread, "input": inputs}
                    if effort:
                        params["effort"] = effort
                    turn = (await self._rpc("turn/start", params))["turn"]["id"]

                    deltas: List[str] = []
                    final = ""
                    tokens: Dict[str, Any] = {}
                    tool_calls_used = 0
                    allowed_items = (
                        _PASSIVE_ITEM_TYPES | _SANDBOX_TOOL_ITEM_TYPES
                        if eff_allow_tools
                        else _PASSIVE_ITEM_TYPES
                    )

                    while True:
                        msg = self.pending.popleft() if self.pending else await self._read()
                        event, p = msg.get("method"), msg.get("params") or {}
                        if p.get("threadId") != thread or p.get("turnId", turn) != turn:
                            continue
                        item = p.get("item", {})
                        if event == "item/agentMessage/delta":
                            deltas.append(p["delta"])
                            yield {"type": "delta", "text": p["delta"]}
                        elif event in ("item/started", "item/completed"):
                            itype = item.get("type")
                            if itype not in allowed_items:
                                raise QuizError(f"Codex 请求了答题范围外的操作（{itype}），已中止")
                            if event == "item/started" and itype in _SANDBOX_TOOL_ITEM_TYPES:
                                tool_calls_used += 1
                                if tool_calls_used > self.cfg.max_tool_calls_per_turn:
                                    raise QuizError(
                                        f"Codex 单轮工具调用超过上限（{self.cfg.max_tool_calls_per_turn} 次），已中止"
                                    )
                                if itype == "webSearch":
                                    yield {"type": "status", "stage": "web_search", "message": "正在联网搜索核对资料…"}
                                else:
                                    yield {"type": "status", "stage": "tool_running", "message": "正在沙箱中运行代码验证…"}
                            if event == "item/completed" and itype == "agentMessage":
                                final = item["text"]
                        elif event == "thread/tokenUsage/updated":
                            tokens = p["tokenUsage"]["total"]
                        elif event == "turn/completed" and p["turn"]["id"] == turn:
                            turn = None
                            if p["turn"]["status"] != "completed":
                                raise QuizError("Codex 答题失败，请检查登录、额度和模型权限")
                            break

                    raw = (final or "".join(deltas)).strip()
                    if not raw:
                        raise QuizError("Codex 返回了空响应")

                    self.turns += 1
                    if not keep_session_open and thread:
                        self.open_threads.pop(thread, None)
                        await self._rpc("thread/unsubscribe", {"threadId": thread})
                        self._cleanup_work_dir(sess_work_dir)
                        thread = None
                        sess_work_dir = None
                    success = True
            except TimeoutError as exc:
                raise QuizError("Codex 答题超时") from exc
            except SessionExpiredError:
                session_expired = True
                raise
            except QuizError:
                raise
            except Exception as exc:
                raise QuizError("Codex 连接或协议异常，请检查服务配置和版本") from exc
            finally:
                if not success and not session_expired:
                    if turn and thread:
                        with suppress(Exception):
                            await asyncio.wait_for(
                                self._rpc("turn/interrupt", {"threadId": thread, "turnId": turn}),
                                2,
                            )
                    if created_new_thread and thread:
                        self.open_threads.pop(thread, None)
                    self._cleanup_work_dir(sess_work_dir if created_new_thread else None)
                    await self._close()
                elif success:
                    self._schedule_idle()

            clean_raw, auto_click_plan = parse_auto_click_block(raw)
            question, answer, explanation = parse_quiz_sections(clean_raw)
            usage = {
                "input_tokens": tokens.get("inputTokens", 0),
                "output_tokens": tokens.get("outputTokens", 0),
                "cache_read_tokens": tokens.get("cachedInputTokens", 0),
                "thinking_tokens": tokens.get("reasoningOutputTokens", 0),
                "total_tokens": tokens.get("totalTokens", 0),
            }
            yield {
                "type": "result",
                "model": model,
                "question": question,
                "answer": answer,
                "explanation": explanation,
                "raw_text": clean_raw,
                "auto_click": auto_click_plan,
                "duration_seconds": round(time.monotonic() - started, 2),
                "usage": usage,
                "warm_hit": warm,
                "worker_turn": self.turns,
                "conversation_id": thread,
                "native_session_id": thread,
                "work_dir": sess_work_dir,
                "tool_calls_used": tool_calls_used,
            }

    async def solve_stream(
        self,
        image_bytes: bytes,
        model: str,
        extra_prompt: str = "",
        allow_tools: bool = True,
    ) -> AsyncIterator[Dict[str, Any]]:
        """Standalone single-turn helper (auto-unsubscribes thread after turn)."""
        eff_allow = bool(allow_tools) and (self.cfg.tool_policy == "sandboxed")
        prompt_text = answer_instructions(extra_prompt, allow_tools=eff_allow)
        async for ev in self.solve_turn_stream(
            model=model,
            prompt_text=prompt_text,
            image_bytes=image_bytes,
            allow_tools=eff_allow,
            keep_session_open=False,
        ):
            yield ev

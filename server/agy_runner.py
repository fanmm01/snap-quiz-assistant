"""Persistent Antigravity ACP (`agy acp --sandbox`) JSON-RPC quiz runner.

Architecture (symmetric with codex_runner.py):
- Maintains a single persistent `agy acp --sandbox --include-default-customizations=false`
  stdio JSON-RPC process as dropped-privilege `logai-agy` (up to `agy_max_turns` turns
  and `worker_idle_sec` idle TTL).
- Native inline Base64 image prompts (`promptCapabilities.image == True`): zero disk
  image writes and zero wasted `read_file` round-trips.
- Per-question isolated `0700` empty working directory + `session/new` (~0.03s) +
  in-process `session/set_model` (~0.00s across all 17 agy models).
- Multi-turn follow-up support: keeps the ACP `sessionId` open until "next question"
  or explicit `close_session` (`session/close`, ~0.00s).
- Controlled sandboxed tool & public web search policy via `evaluate_agy_tool_permission`.
"""

from __future__ import annotations

import asyncio
import base64
import json
import logging
import os
import shutil
import signal
import tempfile
import time
from collections import deque
from contextlib import suppress
from typing import Any, AsyncIterator, Dict, List, Optional, Set

from config import ServerConfig
from quiz_common import (
    QuizError,
    SessionExpiredError,
    _SAFE_PROXY_ENV_KEYS,
    _SHELL_RUN_TOOLS,
    _SHELL_STATUS_TOOLS,
    answer_instructions,
    detect_image_ext,
    evaluate_agy_tool_permission,
    image_mime_type,
    parse_auto_click_block,
    parse_quiz_sections,
    tool_boundary_instructions,
)


logger = logging.getLogger("snapquiz.agy")

_PERMISSION_GATED_TOOLS = _SHELL_RUN_TOOLS | frozenset({
    "write_file",
    "edit_file",
    "write_to_file",
    "replace_file_content",
    "multi_replace_file_content",
})


class AgyRunnerError(QuizError):
    """Raised when agy ACP invocation fails."""


class AgySecurityViolation(AgyRunnerError):
    """Raised when agy attempts an unauthorized or out-of-sandbox tool call."""


async def _kill_process_group(proc: asyncio.subprocess.Process) -> None:
    if proc.returncode is not None:
        return
    try:
        os.killpg(proc.pid, signal.SIGTERM)
    except (ProcessLookupError, PermissionError, OSError):
        try:
            proc.terminate()
        except ProcessLookupError:
            pass
    try:
        await asyncio.wait_for(proc.wait(), timeout=1.5)
        return
    except asyncio.TimeoutError:
        pass
    try:
        os.killpg(proc.pid, signal.SIGKILL)
    except (ProcessLookupError, PermissionError, OSError):
        try:
            proc.kill()
        except ProcessLookupError:
            pass
    with suppress(Exception):
        await asyncio.wait_for(proc.wait(), timeout=1.5)


class AgyQuizRunner:
    """One serialized persistent `agy acp --sandbox` server supporting multi-turn sessions."""

    def __init__(self, cfg: ServerConfig) -> None:
        self.cfg = cfg
        self.lock = asyncio.Lock()
        self.proc: Optional[asyncio.subprocess.Process] = None
        self.stderr_task: Optional[asyncio.Task] = None
        self.stderr_buf = bytearray()
        self.base_work_dir: Optional[str] = None
        self.idle_timer: Optional[asyncio.TimerHandle] = None

        self.initialized = False
        self.model: Optional[str] = None
        self.available_models: Set[str] = set()
        self.turns = 0
        self.seq = 0
        self.pending: deque = deque()
        # Maps open ACP sessionId -> isolated per-question work_dir
        self.open_sessions: Dict[str, str] = {}

    def start_background_tasks(self) -> None:
        return

    def warm_status(self) -> Dict[str, Any]:
        alive = self.proc is not None and self.proc.returncode is None
        ready = alive and self.initialized
        return {
            "warm": ready,
            "initialized": ready,
            "protocol": "acp",
            "model": self.model if ready else None,
            "turns_completed": self.turns,
            "max_turns": self.cfg.agy_max_turns,
            "open_sessions": len(self.open_sessions),
        }

    def _build_acp_command(self) -> List[str]:
        return [
            self.cfg.agy_bin,
            "acp",
            "--sandbox",
            "--include-default-customizations=false",
        ]

    def _get_agy_uid_gid(self) -> Optional[tuple[int, int]]:
        if os.name != "posix" or not self.cfg.agy_user:
            return None
        import pwd

        account = pwd.getpwnam(self.cfg.agy_user)
        if not account.pw_uid or os.geteuid() not in (0, account.pw_uid):
            raise AgyRunnerError("请配置独立的非 root agy 服务账号")
        return account.pw_uid, account.pw_gid

    def _ensure_work_root(self) -> str:
        work_root = os.path.join(self.cfg.agy_home, self.cfg.work_subdir)
        os.makedirs(work_root, exist_ok=True)
        ug = self._get_agy_uid_gid()
        if ug and os.geteuid() == 0:
            os.chown(work_root, ug[0], ug[1])
            os.chmod(work_root, 0o700)
        return work_root

    def create_work_dir(self, prefix: str = "sess_") -> str:
        work_root = self._ensure_work_root()
        work_dir = tempfile.mkdtemp(prefix=prefix, dir=work_root)
        ug = self._get_agy_uid_gid()
        if ug and os.geteuid() == 0:
            os.chown(work_dir, ug[0], ug[1])
        if os.name == "posix":
            with suppress(OSError):
                os.chmod(work_dir, 0o700)
        return work_dir

    def cleanup_work_dir(self, work_dir: Optional[str]) -> None:
        if work_dir and os.path.isdir(work_dir):
            shutil.rmtree(work_dir, ignore_errors=True)

    async def _drain_stderr(self, stream: Optional[asyncio.StreamReader]) -> None:
        if stream is None:
            return
        try:
            while True:
                chunk = await stream.read(4096)
                if not chunk:
                    break
                self.stderr_buf.extend(chunk)
                if len(self.stderr_buf) > 16384:
                    del self.stderr_buf[:-16384]
        except Exception:
            pass

    def _stderr_tail(self) -> str:
        return self.stderr_buf.decode("utf-8", errors="replace").strip()[-400:]

    async def _send(self, msg: Dict[str, Any]) -> None:
        if self.proc is None or self.proc.stdin is None or self.proc.returncode is not None:
            raise AgyRunnerError("agy acp 进程未运行")
        self.proc.stdin.write((json.dumps(msg, ensure_ascii=False) + "\n").encode("utf-8"))
        await self.proc.stdin.drain()

    async def _read_line_json(self) -> Dict[str, Any]:
        if self.proc is None or self.proc.stdout is None:
            raise AgyRunnerError("agy acp 进程未运行")
        while True:
            line = await self.proc.stdout.readline()
            if not line:
                tail = self._stderr_tail()
                detail = f" ({tail})" if tail else ""
                raise AgyRunnerError(f"agy acp 进程异常退出{detail}")
            text = line.decode("utf-8", errors="replace").strip()
            if not text:
                continue
            try:
                return json.loads(text)
            except json.JSONDecodeError:
                logger.debug("Ignoring non-JSON line from agy acp stdout: %s", text[:160])

    async def _reply_permission(self, req_id: Any, options: List[Dict[str, Any]], allow: bool) -> None:
        want_kind = "allow_once" if allow else "reject_once"
        opt_id = next((o.get("optionId") for o in options if o.get("kind") == want_kind), None)
        if not opt_id:
            opt_id = "allow" if allow else "deny"
        await self._send({
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {"outcome": {"outcome": "selected", "optionId": opt_id}},
        })

    async def _rpc(self, method: str, params: Dict[str, Any]) -> Dict[str, Any]:
        self.seq += 1
        req_id = self.seq
        await self._send({"jsonrpc": "2.0", "id": req_id, "method": method, "params": params})
        while True:
            msg = await self._read_line_json()
            if "method" in msg and "id" in msg:
                # Deny any unexpected server-initiated request outside an active prompt turn
                if msg.get("method") == "session/request_permission":
                    opts = (msg.get("params") or {}).get("options") or []
                    await self._reply_permission(msg["id"], opts, allow=False)
                else:
                    await self._send({
                        "jsonrpc": "2.0",
                        "id": msg["id"],
                        "error": {"code": -32601, "message": "Denied"},
                    })
                continue
            if msg.get("id") == req_id:
                if "error" in msg:
                    err = msg["error"]
                    emsg = err.get("message", str(err)) if isinstance(err, dict) else str(err)
                    raise AgyRunnerError(f"agy acp {method} 失败: {emsg}")
                return msg.get("result") or {}
            self.pending.append(msg)

    async def _connect(self) -> None:
        self.stderr_buf.clear()
        self.base_work_dir = self.create_work_dir(prefix="acp_base_")
        opts: Dict[str, Any] = {}
        env = {k: os.environ[k] for k in (*_SAFE_PROXY_ENV_KEYS, "SystemRoot") if k in os.environ}
        env.update(
            HOME=self.cfg.agy_home,
            USER=self.cfg.agy_user or os.environ.get("USER", "snapquiz"),
            LANG="C.UTF-8",
            PATH="/usr/local/bin:/usr/bin:/bin",
        )
        ug = self._get_agy_uid_gid()
        if os.name == "posix":
            if ug and os.geteuid() == 0:
                opts.update(user=ug[0], group=ug[1], extra_groups=[])
            opts["start_new_session"] = True

        cmd = self._build_acp_command()
        self.proc = await asyncio.create_subprocess_exec(
            *cmd,
            cwd=self.base_work_dir,
            env=env,
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            limit=max(self.cfg.max_total_image_bytes * 2, self.cfg.max_image_bytes * 2) + 4 * 1024 * 1024,
            **opts,
        )
        self.stderr_task = asyncio.create_task(self._drain_stderr(self.proc.stderr))

        init_res = await self._rpc(
            "initialize",
            {
                "protocolVersion": 1,
                "clientCapabilities": {},
                "clientInfo": {"name": "snapquiz", "version": "1.3.0"},
            },
        )
        caps = init_res.get("agentCapabilities") or {}
        prompt_caps = caps.get("promptCapabilities") or {}
        if not prompt_caps.get("image"):
            raise AgyRunnerError("当前 agy acp 版本不支持内联图片输入")

        # 0-token warmup session/new -> caches availableModels and boots backend language server
        probe = await self._rpc("session/new", {"cwd": self.base_work_dir, "mcpServers": []})
        probe_sid = probe.get("sessionId")
        models_obj = probe.get("models") or {}
        avail = models_obj.get("availableModels") or []
        self.available_models = {
            str(m["modelId"]).strip()
            for m in avail
            if isinstance(m, dict) and m.get("modelId")
        }
        if probe_sid:
            with suppress(Exception):
                await self._rpc("session/close", {"sessionId": probe_sid})

        self.initialized = True
        self.turns = 0
        self.model = self.cfg.default_model
        self.pending.clear()
        logger.info(
            "agy acp initialized pid=%s available_models=%d",
            self.proc.pid if self.proc else None,
            len(self.available_models),
        )

    async def _close(self) -> None:
        if self.idle_timer:
            self.idle_timer.cancel()
            self.idle_timer = None
        self.initialized = False
        self.model = None
        self.turns = 0
        self.pending.clear()
        old_sessions = list(self.open_sessions.values())
        self.open_sessions.clear()

        proc = self.proc
        self.proc = None
        if proc is not None:
            if proc.stdin:
                with suppress(Exception):
                    proc.stdin.close()
            with suppress(asyncio.TimeoutError):
                await asyncio.wait_for(proc.wait(), timeout=1.0)
            if os.name == "posix":
                await _kill_process_group(proc)
            elif proc.returncode is None:
                with suppress(Exception):
                    proc.kill()
                with suppress(Exception):
                    await asyncio.wait_for(proc.wait(), timeout=1.5)

        if self.stderr_task:
            self.stderr_task.cancel()
            with suppress(Exception):
                await self.stderr_task
            self.stderr_task = None

        for wd in old_sessions:
            self.cleanup_work_dir(wd)
        if self.base_work_dir:
            self.cleanup_work_dir(self.base_work_dir)
            self.base_work_dir = None

    async def shutdown(self) -> None:
        async with self.lock:
            await self._close()

    def _schedule_idle(self) -> None:
        if self.idle_timer:
            self.idle_timer.cancel()
        self.idle_timer = asyncio.get_running_loop().call_later(
            self.cfg.worker_idle_sec,
            lambda: asyncio.create_task(self.shutdown()),
        )

    async def _ensure_connected(self, model: str, *, allow_rollover: bool = True) -> bool:
        if self.idle_timer:
            self.idle_timer.cancel()
            self.idle_timer = None
        alive = self.warm_status()["warm"]
        need_restart = (not alive) or (allow_rollover and self.turns >= self.cfg.agy_max_turns and not self.open_sessions)
        warm_hit = not need_restart
        if need_restart:
            await self._close()
            await self._connect()
        if self.available_models and model not in self.available_models:
            raise AgyRunnerError(f"远端 agy 账号暂不可用模型 '{model}'")
        self.model = model
        return warm_hit

    async def ensure_warm(self, model: str) -> Dict[str, Any]:
        async with self.lock:
            try:
                async with asyncio.timeout(30):
                    await self._ensure_connected(model)
                    self._schedule_idle()
                    return self.warm_status()
            except QuizError:
                if not self.warm_status()["warm"]:
                    await self._close()
                raise
            except Exception as exc:
                await self._close()
                raise AgyRunnerError(f"agy acp 预热失败: {exc}") from exc

    async def close_session(self, native_session_id: Optional[str], work_dir: Optional[str] = None) -> None:
        async with self.lock:
            tracked_wd = self.open_sessions.pop(native_session_id, None) if native_session_id else None
            if native_session_id and self.warm_status()["warm"]:
                with suppress(Exception):
                    async with asyncio.timeout(3):
                        await self._rpc("session/close", {"sessionId": native_session_id})
            self.cleanup_work_dir(work_dir or tracked_wd)
            if self.warm_status()["warm"]:
                self._schedule_idle()

    async def _cancel_active_prompt(self, sid: str, prompt_req_id: int) -> bool:
        """Send session/cancel and wait briefly for the prompt response to drain cleanly."""
        try:
            await self._send({"jsonrpc": "2.0", "method": "session/cancel", "params": {"sessionId": sid}})
            async with asyncio.timeout(2.5):
                while True:
                    msg = await self._read_line_json()
                    if "method" in msg and "id" in msg:
                        if msg.get("method") == "session/request_permission":
                            opts = (msg.get("params") or {}).get("options") or []
                            await self._reply_permission(msg["id"], opts, allow=False)
                        else:
                            await self._send({
                                "jsonrpc": "2.0",
                                "id": msg["id"],
                                "error": {"code": -32601, "message": "Cancelled"},
                            })
                        continue
                    if msg.get("id") == prompt_req_id:
                        return True
        except Exception:
            return False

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
        """Execute one turn (initial screenshot(s) or follow-up) on the persistent agy acp server."""
        raw_images: List[bytes] = list(images) if images is not None else ([image_bytes] if image_bytes else [])
        image_blocks: List[Dict[str, Any]] = []
        for raw_img in raw_images:
            ext = detect_image_ext(raw_img)
            mime = image_mime_type(ext)
            b64 = base64.b64encode(raw_img).decode("ascii")
            image_blocks.append({"type": "image", "data": b64, "mimeType": mime})

        eff_allow_tools = bool(allow_tools) and (self.cfg.tool_policy == "sandboxed")
        short_label = self.cfg.model_short_label(model)
        yield {
            "type": "status",
            "stage": "queued",
            "message": f"正在准备 {short_label}…",
        }

        async with self.lock:
            started = time.monotonic()
            sid: Optional[str] = None
            sess_work_dir: Optional[str] = None
            created_new_session = False
            prompt_req_id: Optional[int] = None
            prompt_finished = False
            clean_cancel = False

            effective_timeout = float(turn_timeout_sec) if (turn_timeout_sec and turn_timeout_sec > 0) else float(self.cfg.timeout_sec)
            try:
                async with asyncio.timeout(effective_timeout):
                    if native_session_id is not None:
                        if not self.warm_status()["warm"] or native_session_id not in self.open_sessions:
                            raise SessionExpiredError("原有 agy 会话已过期，正在无感续接上下文…")
                        warm_hit = True
                        if self.idle_timer:
                            self.idle_timer.cancel()
                            self.idle_timer = None
                        if self.available_models and model not in self.available_models:
                            raise AgyRunnerError(f"远端 agy 账号暂不可用模型 '{model}'")
                        self.model = model
                        sid = native_session_id
                        sess_work_dir = work_dir or self.open_sessions[sid]
                    else:
                        warm_hit = await self._ensure_connected(model, allow_rollover=True)
                        sess_work_dir = self.create_work_dir(prefix="sess_")
                        created_new_session = True
                        new_res = await self._rpc(
                            "session/new",
                            {
                                "cwd": sess_work_dir,
                                "mcpServers": [],
                                "_meta": {
                                    "antigravity": {
                                        "systemPrompt": {
                                            "append": tool_boundary_instructions(eff_allow_tools),
                                        }
                                    }
                                },
                            },
                        )
                        sid = new_res.get("sessionId")
                        if not sid:
                            raise AgyRunnerError("agy acp session/new 未返回 sessionId")
                        self.open_sessions[sid] = sess_work_dir

                    await self._rpc("session/set_model", {"sessionId": sid, "modelId": model})

                    if len(image_blocks) > 1:
                        yield {
                            "type": "status",
                            "stage": "reading_image",
                            "message": f"{short_label} 正在识别 {len(image_blocks)} 页连续截图并思考…",
                        }
                    elif len(image_blocks) == 1:
                        yield {
                            "type": "status",
                            "stage": "reading_image",
                            "message": f"{short_label} 正在识别截图并思考…",
                        }
                    else:
                        yield {
                            "type": "status",
                            "stage": "thinking",
                            "message": f"{short_label} 正在分析追问…",
                        }

                    prompt_blocks: List[Dict[str, Any]] = [{"type": "text", "text": prompt_text}]
                    prompt_blocks.extend(image_blocks)

                    self.seq += 1
                    prompt_req_id = self.seq
                    self.pending.clear()
                    await self._send({
                        "jsonrpc": "2.0",
                        "id": prompt_req_id,
                        "method": "session/prompt",
                        "params": {"sessionId": sid, "prompt": prompt_blocks},
                    })

                    chunks: List[str] = []
                    thought_notified = False
                    counted_tool_ids: Set[str] = set()
                    pending_deny_ids: Set[str] = set()
                    denied_count = 0
                    usage_raw: Dict[str, Any] = {}

                    while True:
                        msg = self.pending.popleft() if self.pending else await self._read_line_json()

                        # 1. Server-initiated JSON-RPC request (permission gate)
                        if "method" in msg and "id" in msg:
                            req_method = msg.get("method")
                            req_id = msg["id"]
                            if req_method == "session/request_permission":
                                params = msg.get("params") or {}
                                tc = params.get("toolCall") or {}
                                opts = params.get("options") or []
                                tname = str(tc.get("name") or "")
                                targs = tc.get("args") or tc.get("rawInput") or {}
                                tid = str(tc.get("toolCallId") or f"req_{req_id}")
                                prior_calls = len(counted_tool_ids - {tid})
                                allowed, stage, umsg = evaluate_agy_tool_permission(
                                    tname,
                                    targs,
                                    sess_work_dir or "",
                                    allow_tools=eff_allow_tools,
                                    calls_used=prior_calls,
                                    max_calls=self.cfg.max_tool_calls_per_turn,
                                )
                                pending_deny_ids.discard(tid)
                                if allowed:
                                    if tname.lower() not in _SHELL_STATUS_TOOLS:
                                        counted_tool_ids.add(tid)
                                    await self._reply_permission(req_id, opts, allow=True)
                                    yield {"type": "status", "stage": stage, "message": umsg}
                                else:
                                    await self._reply_permission(req_id, opts, allow=False)
                                    denied_count += 1
                                    logger.warning("agy acp denied permission tool=%s reason=%s", tname, stage)
                                    if not eff_allow_tools or denied_count >= 5:
                                        raise AgySecurityViolation(umsg)
                            else:
                                await self._send({
                                    "jsonrpc": "2.0",
                                    "id": req_id,
                                    "error": {"code": -32601, "message": "Denied"},
                                })
                            continue

                        # 2. Final JSON-RPC response for session/prompt
                        if msg.get("id") == prompt_req_id:
                            prompt_finished = True
                            if "error" in msg:
                                err = msg["error"]
                                emsg = err.get("message", str(err)) if isinstance(err, dict) else str(err)
                                raise AgyRunnerError(f"agy 解题失败: {emsg}")
                            res_obj = msg.get("result") or {}
                            if isinstance(res_obj.get("usage"), dict):
                                usage_raw = res_obj["usage"]
                            stop_reason = res_obj.get("stopReason", "end_turn")
                            if stop_reason == "cancelled":
                                raise AgyRunnerError("本次解题已取消")
                            break

                        # 3. Streaming notifications
                        if msg.get("method") != "session/update":
                            continue
                        params = msg.get("params") or {}
                        if params.get("sessionId") and params.get("sessionId") != sid:
                            continue
                        upd = params.get("update") or {}
                        utype = upd.get("sessionUpdate")

                        if utype == "agent_message_chunk":
                            content = upd.get("content") or {}
                            if content.get("type") == "text":
                                text = content.get("text") or ""
                                if text:
                                    chunks.append(text)
                                    yield {"type": "delta", "text": text}
                        elif utype == "agent_thought_chunk":
                            if not thought_notified:
                                thought_notified = True
                                yield {
                                    "type": "status",
                                    "stage": "thinking",
                                    "message": f"{short_label} 正在深度推理…",
                                }
                        elif utype == "tool_call":
                            tname = str(upd.get("name") or "")
                            targs = upd.get("args") or upd.get("rawInput") or {}
                            tid = str(upd.get("toolCallId") or "")
                            prior_calls = len(counted_tool_ids - ({tid} if tid else set()))
                            allowed, stage, umsg = evaluate_agy_tool_permission(
                                tname,
                                targs,
                                sess_work_dir or "",
                                allow_tools=eff_allow_tools,
                                calls_used=prior_calls,
                                max_calls=self.cfg.max_tool_calls_per_turn,
                            )
                            if allowed:
                                if tid and tname.lower() not in _SHELL_STATUS_TOOLS:
                                    counted_tool_ids.add(tid)
                                yield {"type": "status", "stage": stage, "message": umsg}
                            else:
                                if not eff_allow_tools:
                                    raise AgySecurityViolation(umsg)
                                if tname.lower() in _PERMISSION_GATED_TOOLS and tid:
                                    # Wait for session/request_permission to issue a graceful deny
                                    pending_deny_ids.add(tid)
                                else:
                                    raise AgySecurityViolation(umsg)
                        elif utype == "tool_call_update":
                            tid = str(upd.get("toolCallId") or "")
                            status = str(upd.get("status") or "").lower()
                            if tid and tid in pending_deny_ids and status == "completed":
                                raise AgySecurityViolation("检测到绕过权限审核的未授权工具执行")
                        elif utype == "usage_update":
                            meta_turn = (upd.get("_meta") or {}).get("antigravity", {}).get("turnUsage")
                            if isinstance(meta_turn, dict):
                                usage_raw = meta_turn

                    raw_text = "".join(chunks).strip()
                    if not raw_text:
                        raise AgyRunnerError("agy 返回了空响应")
                    if raw_text.startswith("⚠ failed to construct executor"):
                        raise AgyRunnerError(f"agy 模型初始化异常，请重试: {raw_text[:140]}")

                    self.turns += 1
                    tool_calls_used = len(counted_tool_ids)

                    if not keep_session_open and sid:
                        self.open_sessions.pop(sid, None)
                        with suppress(Exception):
                            await self._rpc("session/close", {"sessionId": sid})
                        self.cleanup_work_dir(sess_work_dir)
                        sid = None
                        sess_work_dir = None

                    self._schedule_idle()
                    clean_raw, auto_click_plan = parse_auto_click_block(raw_text)
                    question, answer, explanation = parse_quiz_sections(clean_raw)
                    usage = {
                        "input_tokens": int(usage_raw.get("inputTokens", 0) or 0),
                        "output_tokens": int(usage_raw.get("outputTokens", 0) or 0),
                        "cache_read_tokens": int(usage_raw.get("cachedReadTokens", 0) or 0),
                        "thinking_tokens": int(usage_raw.get("thoughtTokens", 0) or 0),
                        "total_tokens": int(usage_raw.get("totalTokens", 0) or 0),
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
                        "warm_hit": warm_hit,
                        "worker_turn": self.turns,
                        "native_session_id": sid,
                        "work_dir": sess_work_dir,
                        "tool_calls_used": tool_calls_used,
                    }
            except TimeoutError as exc:
                if sid and prompt_req_id and not prompt_finished:
                    clean_cancel = await self._cancel_active_prompt(sid, prompt_req_id)
                raise AgyRunnerError("agy 答题超时") from exc
            except SessionExpiredError:
                raise
            except QuizError:
                if sid and prompt_req_id and not prompt_finished:
                    clean_cancel = await self._cancel_active_prompt(sid, prompt_req_id)
                raise
            except asyncio.CancelledError:
                if sid and prompt_req_id and not prompt_finished:
                    clean_cancel = await self._cancel_active_prompt(sid, prompt_req_id)
                raise
            except Exception as exc:
                raise AgyRunnerError(f"agy acp 通信异常: {exc}") from exc
            finally:
                if not prompt_finished:
                    if clean_cancel and self.warm_status()["warm"]:
                        if created_new_session and sid:
                            self.open_sessions.pop(sid, None)
                            with suppress(Exception):
                                await asyncio.wait_for(self._rpc("session/close", {"sessionId": sid}), 2.0)
                            self.cleanup_work_dir(sess_work_dir)
                        self._schedule_idle()
                    elif prompt_req_id is not None:
                        await self._close()
                    elif created_new_session and sess_work_dir:
                        if sid:
                            self.open_sessions.pop(sid, None)
                        self.cleanup_work_dir(sess_work_dir)

    async def solve_stream(
        self,
        image_bytes: bytes,
        model: str,
        extra_prompt: str = "",
        allow_tools: bool = True,
    ) -> AsyncIterator[Dict[str, Any]]:
        """Standalone single-turn helper (auto-closes session after turn)."""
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

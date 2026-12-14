"""Route whitelisted model IDs and manage multi-turn quiz sessions across agy & Codex."""

from __future__ import annotations

import asyncio
import logging
import time
import uuid
from collections import OrderedDict
from contextlib import suppress
from dataclasses import dataclass, field
from typing import Any, AsyncIterator, Dict, List, Optional

from agy_runner import AgyQuizRunner
from codex_runner import CodexQuizRunner
from config import ServerConfig, codex_spec
from quiz_common import (
    QuizError,
    SessionExpiredError,
    answer_instructions,
    build_cross_engine_context,
    followup_instructions,
)


logger = logging.getLogger("snapquiz.sessions")


@dataclass
class QuizSession:
    session_id: str
    engine_name: str  # "agy" | "codex"
    native_session_id: Optional[str]
    model: str
    work_dir: Optional[str]
    allow_tools: bool
    turn_count: int = 1
    last_used: float = field(default_factory=time.monotonic)
    bridge_ctx: Optional[Dict[str, Any]] = None
    history: List[Dict[str, str]] = field(default_factory=list)


class QuizRunner:
    def __init__(self, cfg: ServerConfig):
        self.cfg = cfg
        self.agy = AgyQuizRunner(cfg)
        self.codex = CodexQuizRunner(cfg)
        self._sessions: "OrderedDict[str, QuizSession]" = OrderedDict()
        self._session_lock = asyncio.Lock()
        self._sweeper_task: Optional[asyncio.Task] = None
        self._overflow_active: Dict[str, int] = {"agy": 0, "codex": 0}
        self._overflow_runners: set = set()

    def engine_name(self, model: str) -> str:
        if model not in self.cfg.allowed_models:
            raise QuizError("模型不在允许列表中")
        return "codex" if model.startswith("codex:") else "agy"

    def engine(self, model: str):
        return self.codex if self.engine_name(model) == "codex" else self.agy

    def _engine_by_name(self, name: str):
        return self.codex if name == "codex" else self.agy

    def warm_status(self) -> Dict[str, Any]:
        return self.engine(self.cfg.default_model).warm_status()

    def workers(self) -> Dict[str, Any]:
        return {
            "agy": self.agy.warm_status(),
            "codex": self.codex.warm_status(),
            "active_sessions": len(self._sessions),
            "overflow_active": dict(self._overflow_active),
            "tool_policy": self.cfg.tool_policy,
        }

    def start_background_tasks(self) -> None:
        self.agy.start_background_tasks()
        if self._sweeper_task is None or self._sweeper_task.done():
            self._sweeper_task = asyncio.create_task(self._sweep_idle_sessions_loop())

    async def _sweep_idle_sessions_loop(self) -> None:
        try:
            while True:
                await asyncio.sleep(60)
                now = time.monotonic()
                expired: List[QuizSession] = []
                async with self._session_lock:
                    for sid in list(self._sessions.keys()):
                        s = self._sessions[sid]
                        if now - s.last_used >= self.cfg.session_idle_sec:
                            expired.append(self._sessions.pop(sid))
                for s in expired:
                    await self._close_native(s)
        except asyncio.CancelledError:
            return

    async def _close_native(self, sess: QuizSession) -> None:
        if sess.native_session_id or sess.work_dir:
            eng = self._engine_by_name(sess.engine_name)
            with suppress(Exception):
                await eng.close_session(sess.native_session_id, sess.work_dir)
            sess.native_session_id = None
            sess.work_dir = None

    async def close_session(self, session_id: str) -> bool:
        if not session_id:
            return False
        async with self._session_lock:
            sess = self._sessions.pop(session_id, None)
        if sess is None:
            return False
        await self._close_native(sess)
        return True

    def set_session_bridge_ctx(self, session_id: str, bridge_ctx: Dict[str, Any]) -> None:
        sess = self._sessions.get(session_id)
        if sess is not None and bridge_ctx:
            sess.bridge_ctx = dict(bridge_ctx)

    async def shutdown(self) -> None:
        if self._sweeper_task:
            self._sweeper_task.cancel()
            with suppress(Exception):
                await self._sweeper_task
            self._sweeper_task = None
        async with self._session_lock:
            sessions = list(self._sessions.values())
            self._sessions.clear()
        for s in sessions:
            await self._close_native(s)
        overflows = list(self._overflow_runners)
        self._overflow_runners.clear()
        await asyncio.gather(
            self.agy.shutdown(),
            self.codex.shutdown(),
            *(ov.shutdown() for ov in overflows),
            return_exceptions=True,
        )

    def _try_acquire_overflow(self, engine_name: str):
        primary = self._engine_by_name(engine_name)
        if not primary.lock.locked():
            return None
        if self._overflow_active.get(engine_name, 0) >= self.cfg.max_bg_overflow_per_engine:
            return None
        self._overflow_active[engine_name] = self._overflow_active.get(engine_name, 0) + 1
        if engine_name == "codex":
            ov = CodexQuizRunner(self.cfg)
        else:
            ov = AgyQuizRunner(self.cfg)
            ov._build_acp_command = self.agy._build_acp_command
        self._overflow_runners.add(ov)
        logger.info("Primary %s busy; spawned ephemeral overflow worker (active=%d)", engine_name, self._overflow_active[engine_name])
        return ov

    async def _release_overflow(self, engine_name: str, ov: Any) -> None:
        try:
            with suppress(Exception):
                await ov.shutdown()
        finally:
            self._overflow_runners.discard(ov)
            self._overflow_active[engine_name] = max(0, self._overflow_active.get(engine_name, 1) - 1)

    async def ensure_warm(self, model: str) -> Dict[str, Any]:
        return await self.engine(model).ensure_warm(model)

    def _can_reuse_native(
        self,
        sess: QuizSession,
        target_engine_name: str,
        target_model: str,
        eff_allow_tools: bool,
    ) -> bool:
        if not sess.native_session_id:
            return False
        if sess.engine_name != target_engine_name:
            return False
        if sess.allow_tools != eff_allow_tools:
            return False
        if target_engine_name == "codex":
            # Codex thread is bound to its base model; effort changes are supported in-thread
            if codex_spec(sess.model)[0] != codex_spec(target_model)[0]:
                return False
        return True

    async def _evict_if_full(self) -> None:
        to_close: List[QuizSession] = []
        async with self._session_lock:
            while len(self._sessions) >= self.cfg.max_active_sessions:
                _, oldest = self._sessions.popitem(last=False)
                to_close.append(oldest)
        for s in to_close:
            await self._close_native(s)

    async def solve_stream(
        self,
        image_bytes: Optional[bytes],
        model: str,
        extra_prompt: str = "",
        *,
        images: Optional[List[bytes]] = None,
        session_id: str = "",
        followup_text: str = "",
        history_context: str = "",
        close_session_id: str = "",
        allow_tools: Optional[bool] = None,
        auto_click: bool = False,
        screen_width: int = 0,
        screen_height: int = 0,
        turn_timeout_sec: Optional[float] = None,
    ) -> AsyncIterator[Dict[str, Any]]:
        target_engine_name = self.engine_name(model)
        target_engine = self._engine_by_name(target_engine_name)
        eff_allow_tools = (
            self.cfg.tool_policy == "sandboxed"
            if allow_tools is None
            else (bool(allow_tools) and self.cfg.tool_policy == "sandboxed")
        )
        eff_images: List[bytes] = list(images) if images is not None else ([image_bytes] if image_bytes else [])

        # Explicitly close previous question session when user starts a new question
        clean_close = (close_session_id or "").strip()
        clean_sid = (session_id or "").strip()
        if clean_close and clean_close != clean_sid:
            await self.close_session(clean_close)

        clean_followup = (followup_text or "").strip()
        clean_history_ctx = (history_context or "").strip()[:16000]
        is_followup = bool(clean_sid) or bool(clean_history_ctx)
        if is_followup and not clean_sid:
            clean_sid = uuid.uuid4().hex[:16]

        if not is_followup:
            if not eff_images:
                raise QuizError("新题目必须上传截图")
            await self._evict_if_full()
            prompt_text = answer_instructions(
                extra_prompt,
                allow_tools=eff_allow_tools,
                image_count=len(eff_images),
                auto_click=auto_click,
                screen_w=screen_width,
                screen_h=screen_height,
            )
            final_res: Optional[Dict[str, Any]] = None
            overflow = self._try_acquire_overflow(target_engine_name)
            run_engine = overflow if overflow is not None else target_engine
            keep_open = overflow is None
            if overflow is None and target_engine.lock.locked():
                yield {"type": "status", "stage": "queued", "message": "前序后台题目仍在运行，排队等待中…"}
            try:
                async for ev in run_engine.solve_turn_stream(
                    model=model,
                    prompt_text=prompt_text,
                    images=eff_images,
                    allow_tools=eff_allow_tools,
                    keep_session_open=keep_open,
                    turn_timeout_sec=turn_timeout_sec,
                ):
                    if ev["type"] == "result":
                        final_res = ev
                    else:
                        yield ev
            finally:
                if overflow is not None:
                    await self._release_overflow(target_engine_name, overflow)

            if final_res is None:
                return

            new_sid = uuid.uuid4().hex[:16]
            sess = QuizSession(
                session_id=new_sid,
                engine_name=target_engine_name,
                native_session_id=final_res.get("native_session_id") if keep_open else None,
                model=model,
                work_dir=final_res.get("work_dir") if keep_open else None,
                allow_tools=eff_allow_tools,
                turn_count=1,
                last_used=time.monotonic(),
                history=[
                    {
                        "kind": "原题",
                        "user_text": extra_prompt.strip(),
                        "question": final_res.get("question", ""),
                        "answer": final_res.get("answer", ""),
                        "explanation": final_res.get("explanation", ""),
                    }
                ],
            )
            async with self._session_lock:
                self._sessions[new_sid] = sess
                self._sessions.move_to_end(new_sid)

            final_res["session_id"] = new_sid
            final_res["is_followup"] = False
            final_res["turn_index"] = 1
            final_res["followup_kind"] = ""
            final_res["bridge_ctx"] = None
            yield final_res
            return

        # Follow-up mode (screenshot supplement, scrolling multi-page supplement, text follow-up, or combined)
        if not eff_images and not clean_followup:
            raise QuizError("追问需要提供补充截图或文字问题")

        img_n = len(eff_images)
        if img_n > 1 and clean_followup:
            followup_kind = f"文字+滚屏追问({img_n}页)"
        elif img_n > 1:
            followup_kind = f"滚屏补充({img_n}页)"
        elif img_n == 1 and clean_followup:
            followup_kind = "截屏+文字追问"
        elif img_n == 1:
            followup_kind = "截屏补充"
        else:
            followup_kind = "文字追问"

        async with self._session_lock:
            existing = self._sessions.get(clean_sid)
            if existing is not None:
                self._sessions.move_to_end(clean_sid)

        final_res = None
        used_native = False

        if existing is not None and self._can_reuse_native(
            existing, target_engine_name, model, eff_allow_tools
        ) and not target_engine.lock.locked():
            prompt_text = followup_instructions(
                image_count=img_n,
                followup_text=clean_followup,
                allow_tools=eff_allow_tools,
            )
            try:
                async for ev in target_engine.solve_turn_stream(
                    model=model,
                    prompt_text=prompt_text,
                    images=eff_images,
                    native_session_id=existing.native_session_id,
                    work_dir=existing.work_dir,
                    allow_tools=eff_allow_tools,
                    keep_session_open=True,
                    turn_timeout_sec=turn_timeout_sec,
                ):
                    if ev["type"] == "result":
                        final_res = ev
                    else:
                        yield ev
                used_native = final_res is not None
            except SessionExpiredError:
                logger.info("Native session %s expired; falling back to context continuation", clean_sid)
                existing.native_session_id = None
                existing.work_dir = None

        if not used_native:
            # Cross-engine switch, tool-policy change, base-model switch, busy primary lock,
            # expired native session, or history-record follow-up continuation
            context_prefix = ""
            if existing is not None:
                context_prefix = build_cross_engine_context(existing.history)
                if not target_engine.lock.locked():
                    await self._close_native(existing)
            elif clean_history_ctx:
                context_prefix = (
                    "[历史搜题记录上下文（用户正在对既往历史题目继续追问）]\n"
                    f"{clean_history_ctx}"
                )
            prompt_text = followup_instructions(
                image_count=img_n,
                followup_text=clean_followup,
                allow_tools=eff_allow_tools,
                context_prefix=context_prefix,
            )
            overflow = self._try_acquire_overflow(target_engine_name)
            run_engine = overflow if overflow is not None else target_engine
            keep_open = overflow is None
            if overflow is None and target_engine.lock.locked():
                yield {"type": "status", "stage": "queued", "message": "前序后台题目仍在运行，排队等待中…"}
            try:
                async for ev in run_engine.solve_turn_stream(
                    model=model,
                    prompt_text=prompt_text,
                    images=eff_images,
                    native_session_id=None,
                    work_dir=None,
                    allow_tools=eff_allow_tools,
                    keep_session_open=keep_open,
                    turn_timeout_sec=turn_timeout_sec,
                ):
                    if ev["type"] == "result":
                        final_res = ev
                    else:
                        yield ev
            finally:
                if overflow is not None:
                    await self._release_overflow(target_engine_name, overflow)
            if not keep_open and final_res is not None:
                final_res["native_session_id"] = None
                final_res["work_dir"] = None

        if final_res is None:
            return

        async with self._session_lock:
            sess = self._sessions.get(clean_sid)
            if sess is None:
                initial_history: List[Dict[str, str]] = []
                if clean_history_ctx:
                    initial_history.append(
                        {
                            "kind": "历史原题",
                            "user_text": "",
                            "question": clean_history_ctx[:3200],
                            "answer": "",
                            "explanation": "",
                        }
                    )
                sess = QuizSession(
                    session_id=clean_sid,
                    engine_name=target_engine_name,
                    native_session_id=final_res.get("native_session_id"),
                    model=model,
                    work_dir=final_res.get("work_dir"),
                    allow_tools=eff_allow_tools,
                    turn_count=2,
                    last_used=time.monotonic(),
                    history=initial_history,
                )
                self._sessions[clean_sid] = sess
            else:
                sess.engine_name = target_engine_name
                sess.native_session_id = final_res.get("native_session_id")
                sess.model = model
                sess.work_dir = final_res.get("work_dir")
                sess.allow_tools = eff_allow_tools
                sess.turn_count += 1
                sess.last_used = time.monotonic()

            sess.history.append(
                {
                    "kind": followup_kind,
                    "user_text": clean_followup,
                    "question": final_res.get("question", ""),
                    "answer": final_res.get("answer", ""),
                    "explanation": final_res.get("explanation", ""),
                }
            )
            self._sessions.move_to_end(clean_sid)
            turn_index = sess.turn_count
            bridge_ctx = dict(sess.bridge_ctx) if sess.bridge_ctx else None

        final_res["session_id"] = clean_sid
        final_res["is_followup"] = True
        final_res["turn_index"] = turn_index
        final_res["followup_kind"] = followup_kind
        final_res["bridge_ctx"] = bridge_ctx
        yield final_res

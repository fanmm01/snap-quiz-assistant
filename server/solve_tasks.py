"""Detached background solve task manager for SnapQuiz v1.5.4+.

When a client enables `continue_on_timeout=1`, `/api/solve` executes the model turn
and logai Bridge archiving inside an independent asyncio.Task whose lifetime is
decoupled from the HTTP SSE response stream:
- Reaching `cfg.timeout_sec` emits a non-fatal `soft_timeout` SSE event while the
  task keeps running up to `cfg.bg_hard_timeout_sec`.
- Client disconnects (retry, next question, or mobile network handoff) unsubscribe
  the dead stream without cancelling the running model turn.
- Completed results remain queryable via `GET /api/solve/task/{task_id}` for 24
  hours (in RAM + atomic JSON disk cache under `records/tasks/`) so clients
  waking from long Android Doze sleep or server restarts can always recover full
  results and persist them to local history.
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import re
import time
import uuid
from collections import OrderedDict
from contextlib import suppress
from dataclasses import dataclass, field
from typing import Any, Awaitable, Callable, Dict, Optional, Set, Tuple

from quiz_common import QuizError

logger = logging.getLogger("snapquiz.tasks")

EventItem = Optional[Tuple[str, Dict[str, Any]]]
_SAFE_TASK_ID_RE = re.compile(r"^[0-9a-f]{8,32}$")


@dataclass
class SolveTask:
    task_id: str
    model: str
    started_monotonic: float
    soft_timeout_sec: float
    hard_timeout_sec: float
    status: str = "running"  # "running" | "done" | "error"
    last_stage: str = "queued"
    last_message: str = "正在准备…"
    partial_text: str = ""
    result_payload: Optional[Dict[str, Any]] = None
    error: str = ""
    finished_monotonic: Optional[float] = None
    subscribers: Set[asyncio.Queue] = field(default_factory=set)
    bg_task: Optional[asyncio.Task] = None


class SolveTaskManager:
    def __init__(
        self,
        max_retained: int = 128,
        retain_ttl_sec: float = 86400.0,
        persist_dir: Optional[str] = None,
    ) -> None:
        self._tasks: "OrderedDict[str, SolveTask]" = OrderedDict()
        self._max_retained = max_retained
        self._retain_ttl_sec = retain_ttl_sec
        self._persist_dir = persist_dir
        self._last_disk_prune = 0.0
        if self._persist_dir:
            with suppress(OSError):
                os.makedirs(self._persist_dir, exist_ok=True)

    def _task_file(self, task_id: str) -> Optional[str]:
        if not self._persist_dir or not _SAFE_TASK_ID_RE.fullmatch(task_id):
            return None
        return os.path.join(self._persist_dir, f"{task_id}.json")

    def _persist_terminal(self, task: SolveTask) -> None:
        path = self._task_file(task.task_id)
        if not path:
            return
        snap = self._build_snapshot_dict(task)
        snap["saved_at_epoch"] = time.time()
        tmp_path = f"{path}.tmp"
        try:
            os.makedirs(self._persist_dir, exist_ok=True)
            with open(tmp_path, "w", encoding="utf-8") as fh:
                json.dump(snap, fh, ensure_ascii=False)
            os.replace(tmp_path, path)
        except OSError as exc:
            logger.warning("Failed to persist solve task %s to disk: %s", task.task_id, exc)
            with suppress(OSError):
                os.remove(tmp_path)

    def _load_persisted(self, task_id: str) -> Optional[Dict[str, Any]]:
        path = self._task_file(task_id)
        if not path or not os.path.isfile(path):
            return None
        try:
            with open(path, "r", encoding="utf-8") as fh:
                data = json.load(fh)
            if not isinstance(data, dict):
                return None
            saved_at = float(data.get("saved_at_epoch") or os.path.getmtime(path))
            if (time.time() - saved_at) >= self._retain_ttl_sec:
                with suppress(OSError):
                    os.remove(path)
                return None
            return data
        except Exception:
            return None

    def _prune_disk(self) -> None:
        if not self._persist_dir or not os.path.isdir(self._persist_dir):
            return
        now_wall = time.time()
        if (now_wall - self._last_disk_prune) < 300.0:
            return
        self._last_disk_prune = now_wall
        try:
            for entry in os.scandir(self._persist_dir):
                if not entry.is_file() or not entry.name.endswith(".json"):
                    continue
                with suppress(OSError):
                    if (now_wall - entry.stat().st_mtime) >= self._retain_ttl_sec:
                        os.remove(entry.path)
        except OSError:
            pass

    def _build_snapshot_dict(self, task: SolveTask) -> Dict[str, Any]:
        end_t = task.finished_monotonic if task.finished_monotonic is not None else time.monotonic()
        snap: Dict[str, Any] = {
            "task_id": task.task_id,
            "status": task.status,
            "model": task.model,
            "elapsed_seconds": round(max(0.0, end_t - task.started_monotonic), 2),
            "soft_timeout_sec": task.soft_timeout_sec,
            "last_stage": task.last_stage,
            "last_message": task.last_message,
            "partial_text_len": len(task.partial_text),
        }
        if task.status == "done" and task.result_payload is not None:
            snap["result"] = task.result_payload
        elif task.status == "error":
            snap["error"] = task.error
        return snap

    def active_count(self) -> int:
        return sum(1 for t in self._tasks.values() if t.status == "running")

    def _prune(self) -> None:
        now = time.monotonic()
        for tid in list(self._tasks.keys()):
            t = self._tasks[tid]
            if t.status != "running" and t.finished_monotonic is not None:
                if (now - t.finished_monotonic) >= self._retain_ttl_sec:
                    self._tasks.pop(tid, None)
        while len(self._tasks) > self._max_retained:
            removed = False
            for tid in list(self._tasks.keys()):
                if self._tasks[tid].status != "running":
                    self._tasks.pop(tid, None)
                    removed = True
                    break
            if not removed:
                break
        self._prune_disk()

    def _broadcast(self, task: SolveTask, item: EventItem) -> None:
        for q in list(task.subscribers):
            with suppress(Exception):
                q.put_nowait(item)

    def start_task(
        self,
        *,
        parsed: Dict[str, Any],
        runner: Any,
        archiver: Any,
        archive_fn: Callable[[Any, Any, Dict[str, Any], Dict[str, Any]], Awaitable[Dict[str, Any]]],
        build_payload_fn: Callable[[Dict[str, Any], Dict[str, Any]], Dict[str, Any]],
        soft_timeout_sec: float,
        hard_timeout_sec: float,
    ) -> SolveTask:
        self._prune()
        task_id = uuid.uuid4().hex[:16]
        task = SolveTask(
            task_id=task_id,
            model=str(parsed.get("model") or ""),
            started_monotonic=time.monotonic(),
            soft_timeout_sec=float(soft_timeout_sec),
            hard_timeout_sec=float(max(soft_timeout_sec, hard_timeout_sec)),
        )
        self._tasks[task_id] = task
        task.bg_task = asyncio.create_task(
            self._run_task(task, parsed, runner, archiver, archive_fn, build_payload_fn),
            name=f"snapquiz_solve_{task_id}",
        )
        return task

    async def _run_task(
        self,
        task: SolveTask,
        parsed: Dict[str, Any],
        runner: Any,
        archiver: Any,
        archive_fn: Callable[[Any, Any, Dict[str, Any], Dict[str, Any]], Awaitable[Dict[str, Any]]],
        build_payload_fn: Callable[[Dict[str, Any], Dict[str, Any]], Dict[str, Any]],
    ) -> None:
        stream_gen = runner.solve_stream(
            image_bytes=parsed["image_bytes"],
            images=parsed["images"],
            model=parsed["model"],
            extra_prompt=parsed["extra_prompt"],
            session_id=parsed["session_id"],
            followup_text=parsed["followup_text"],
            history_context=parsed.get("history_context", ""),
            close_session_id=parsed["close_session_id"],
            allow_tools=parsed["allow_tools"],
            auto_click=parsed["auto_click"],
            screen_width=parsed["screen_width"],
            screen_height=parsed["screen_height"],
            turn_timeout_sec=task.hard_timeout_sec,
        )
        try:
            final_res: Optional[Dict[str, Any]] = None
            async for ev in stream_gen:
                etype = ev["type"]
                if etype == "status":
                    task.last_stage = str(ev.get("stage") or "")
                    task.last_message = str(ev.get("message") or "分析中…")
                    self._broadcast(task, ("status", {"stage": task.last_stage, "message": task.last_message}))
                elif etype == "delta":
                    txt = str(ev.get("text") or "")
                    if txt:
                        task.partial_text += txt
                        self._broadcast(task, ("delta", {"text": txt}))
                elif etype == "result":
                    final_res = ev

            if final_res is None:
                task.status = "error"
                task.error = "未收到模型结果"
                task.finished_monotonic = time.monotonic()
                self._persist_terminal(task)
                self._broadcast(task, ("error", {"error": task.error}))
                return

            task.last_stage = "archiving"
            task.last_message = "正在保存记录至 logai Bridge…"
            self._broadcast(task, ("status", {"stage": task.last_stage, "message": task.last_message}))

            bridge_info = await archive_fn(archiver, runner, parsed, final_res)
            payload = build_payload_fn(final_res, bridge_info)
            task.result_payload = payload
            task.status = "done"
            task.finished_monotonic = time.monotonic()
            self._persist_terminal(task)
            logger.info(
                "bg-managed solve done task=%s model=%s dur=%.2fs warm=%s turn=%s sid=%s idx=%s tools=%s bridge_ok=%s ref=%s subs=%d",
                task.task_id,
                final_res["model"],
                final_res["duration_seconds"],
                final_res.get("warm_hit"),
                final_res.get("worker_turn"),
                final_res.get("session_id", "")[:8],
                final_res.get("turn_index"),
                final_res.get("tool_calls_used", 0),
                bridge_info.get("ok"),
                bridge_info.get("ref", ""),
                len(task.subscribers),
            )
            self._broadcast(task, ("done", payload))
        except asyncio.CancelledError:
            task.status = "error"
            task.error = "服务正在关闭，任务已取消"
            task.finished_monotonic = time.monotonic()
            self._persist_terminal(task)
            self._broadcast(task, ("error", {"error": task.error}))
            raise
        except QuizError as exc:
            logger.warning("bg-managed solve failed task=%s: %s", task.task_id, exc)
            task.status = "error"
            task.error = str(exc)
            task.finished_monotonic = time.monotonic()
            self._persist_terminal(task)
            self._broadcast(task, ("error", {"error": task.error}))
        except Exception as exc:
            logger.exception("bg-managed solve unexpected error task=%s", task.task_id)
            task.status = "error"
            task.error = f"服务器内部错误: {exc}"
            task.finished_monotonic = time.monotonic()
            self._persist_terminal(task)
            self._broadcast(task, ("error", {"error": task.error}))
        finally:
            with suppress(Exception):
                await stream_gen.aclose()
            self._broadcast(task, None)

    def subscribe(self, task: SolveTask) -> asyncio.Queue:
        q: asyncio.Queue = asyncio.Queue()
        if task.status == "done" and task.result_payload is not None:
            q.put_nowait(("done", task.result_payload))
            q.put_nowait(None)
            return q
        if task.status == "error":
            q.put_nowait(("error", {"error": task.error or "未知解题错误"}))
            q.put_nowait(None)
            return q
        task.subscribers.add(q)
        return q

    def unsubscribe(self, task: SolveTask, q: asyncio.Queue) -> None:
        task.subscribers.discard(q)

    def get_snapshot(self, task_id: str) -> Optional[Dict[str, Any]]:
        self._prune()
        task = self._tasks.get(task_id)
        if task is not None:
            return self._build_snapshot_dict(task)
        return self._load_persisted(task_id)

    async def shutdown(self) -> None:
        running = [t.bg_task for t in self._tasks.values() if t.bg_task and not t.bg_task.done()]
        for bt in running:
            bt.cancel()
        if running:
            await asyncio.gather(*running, return_exceptions=True)
        self._tasks.clear()

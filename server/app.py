"""SnapQuiz aiohttp HTTP + SSE server (agy acp & Codex, multi-turn follow-ups, logai Bridge, app updates)."""

from __future__ import annotations

import asyncio
import hmac
import json
import logging
import os
import re
import sys
import time
from typing import Any, Dict, List, Optional

from aiohttp import web

from bridge_archiver import BridgeArchiver
from config import ServerConfig, load_config
from quiz_common import QuizError, detect_image_ext
from quiz_runner import QuizRunner
from solve_tasks import SolveTaskManager


logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
    stream=sys.stdout,
)
logger = logging.getLogger("snapquiz")

_SAFE_APK_NAME_RE = re.compile(r"^[A-Za-z0-9._-]+\.apk$")


def _check_auth(request: web.Request, cfg: ServerConfig) -> bool:
    if not cfg.api_token:
        return True
    auth = request.headers.get("Authorization", "").strip()
    token = ""
    if auth.lower().startswith("bearer "):
        token = auth[7:].strip()
    elif auth:
        token = auth
    if not token:
        token = request.query.get("token", "").strip()
    return bool(token) and hmac.compare_digest(token, cfg.api_token)


def _format_sse(event: str, payload: Dict[str, Any]) -> bytes:
    body = json.dumps(payload, ensure_ascii=False)
    return f"event: {event}\ndata: {body}\n\n".encode("utf-8")


async def handle_health(request: web.Request) -> web.Response:
    cfg: ServerConfig = request.app["cfg"]
    runner: QuizRunner = request.app["runner"]
    task_mgr: SolveTaskManager = request.app["tasks"]
    return web.json_response(
        {
            "status": "ok",
            "service": "snap-quiz-server",
            "version": "1.6.0",
            "default_model": cfg.default_model,
            "allowed_models": list(cfg.allowed_models),
            "tool_policy": cfg.tool_policy,
            "max_images_per_turn": cfg.max_images_per_turn,
            "soft_timeout_sec": cfg.timeout_sec,
            "bg_hard_timeout_sec": cfg.bg_hard_timeout_sec,
            "active_bg_tasks": task_mgr.active_count(),
            "worker": runner.warm_status(),
            "workers": runner.workers(),
        }
    )


async def handle_models(request: web.Request) -> web.Response:
    cfg: ServerConfig = request.app["cfg"]
    if not _check_auth(request, cfg):
        return web.json_response({"status": "error", "error": "unauthorized"}, status=401)
    runner: QuizRunner = request.app["runner"]
    return web.json_response(
        {
            "status": "ok",
            "default_model": cfg.default_model,
            "tool_policy": cfg.tool_policy,
            "models": [
                {
                    "id": mid,
                    "label": cfg.model_label(mid),
                    "short_label": cfg.model_short_label(mid),
                }
                for mid in cfg.allowed_models
            ],
            "default_bridge_group_id": cfg.default_bridge_group_id,
            "default_bridge_mode": cfg.default_bridge_mode,
            "worker": runner.warm_status(),
            "workers": runner.workers(),
        }
    )


async def handle_warmup(request: web.Request) -> web.Response:
    cfg: ServerConfig = request.app["cfg"]
    if not _check_auth(request, cfg):
        return web.json_response({"status": "error", "error": "unauthorized"}, status=401)

    model = cfg.default_model
    try:
        body = await request.json()
        if isinstance(body, dict) and body.get("model"):
            model = str(body["model"]).strip()
    except Exception:
        pass

    if model not in cfg.allowed_models:
        return web.json_response(
            {
                "status": "error",
                "error": f"模型 '{model}' 不在允许列表中",
                "allowed_models": list(cfg.allowed_models),
            },
            status=400,
        )

    runner: QuizRunner = request.app["runner"]
    try:
        st = await runner.ensure_warm(model)
        return web.json_response({"status": "ok", "worker": st})
    except Exception as exc:
        logger.warning("warmup failed for model=%s: %s", model, exc)
        return web.json_response({"status": "error", "error": str(exc)}, status=500)


async def handle_session_close(request: web.Request) -> web.Response:
    cfg: ServerConfig = request.app["cfg"]
    if not _check_auth(request, cfg):
        return web.json_response({"status": "error", "error": "unauthorized"}, status=401)

    session_id = ""
    try:
        body = await request.json()
        if isinstance(body, dict):
            session_id = str(body.get("session_id") or "").strip()
    except Exception:
        pass

    if not session_id:
        return web.json_response({"status": "ok", "closed": False})

    runner: QuizRunner = request.app["runner"]
    closed = await runner.close_session(session_id)
    return web.json_response({"status": "ok", "closed": closed, "session_id": session_id})


async def handle_app_latest(request: web.Request) -> web.Response:
    """Return latest Android release metadata from updates/latest.json."""
    cfg: ServerConfig = request.app["cfg"]
    if not _check_auth(request, cfg):
        return web.json_response({"status": "error", "error": "unauthorized"}, status=401)

    meta_path = os.path.join(cfg.updates_dir, "latest.json")
    if not os.path.isfile(meta_path):
        return web.json_response(
            {"status": "ok", "available": False, "message": "服务端暂未发布更新包"},
        )
    try:
        with open(meta_path, "r", encoding="utf-8") as fh:
            meta = json.load(fh)
        meta["status"] = "ok"
        meta["available"] = True
        return web.json_response(meta)
    except Exception as exc:
        return web.json_response({"status": "error", "error": f"读取版本信息失败: {exc}"}, status=500)


async def handle_app_download(request: web.Request) -> web.StreamResponse:
    """Serve signed APK from updates_dir with strict filename validation."""
    cfg: ServerConfig = request.app["cfg"]
    if not _check_auth(request, cfg):
        return web.json_response({"status": "error", "error": "unauthorized"}, status=401)

    filename = request.match_info.get("filename", "").strip()
    if not _SAFE_APK_NAME_RE.match(filename):
        return web.json_response({"status": "error", "error": "invalid filename"}, status=400)

    target = os.path.realpath(os.path.join(cfg.updates_dir, filename))
    root = os.path.realpath(cfg.updates_dir)
    if not target.startswith(root + os.sep) or not os.path.isfile(target):
        return web.json_response({"status": "error", "error": "apk not found"}, status=404)

    return web.FileResponse(
        path=target,
        headers={
            "Content-Type": "application/vnd.android.package-archive",
            "Content-Disposition": f'attachment; filename="{filename}"',
        },
    )


async def _parse_solve_multipart(
    request: web.Request,
    cfg: ServerConfig,
) -> Dict[str, Any]:
    images: List[bytes] = []
    total_img_bytes = 0
    model = cfg.default_model
    extra_prompt = ""
    session_id = ""
    followup_text = ""
    history_context = ""
    close_session_id = ""
    allow_tools: Optional[bool] = None
    auto_click = False
    screen_width = 0
    screen_height = 0
    bridge_group_id = cfg.default_bridge_group_id
    bridge_mode = cfg.default_bridge_mode
    stream = True
    continue_on_timeout = False

    def _apply_field(name: str, val: str) -> None:
        nonlocal model, extra_prompt, session_id, followup_text, history_context, close_session_id
        nonlocal allow_tools, auto_click, screen_width, screen_height, bridge_group_id, bridge_mode, stream, continue_on_timeout
        if name == "model":
            if val.strip():
                model = val.strip()
        elif name == "extra_prompt":
            extra_prompt = val.strip()
        elif name == "session_id":
            session_id = val.strip()[:64]
        elif name == "followup_text":
            followup_text = val.strip()[:2000]
        elif name == "history_context":
            history_context = val.strip()[:16000]
        elif name == "close_session_id":
            close_session_id = val.strip()[:64]
        elif name == "allow_tools":
            low = val.strip().lower()
            if low in ("1", "true", "yes"):
                allow_tools = True
            elif low in ("0", "false", "no"):
                allow_tools = False
        elif name == "auto_click":
            auto_click = val.strip().lower() in ("1", "true", "yes")
        elif name == "screen_width":
            v = val.strip()
            if v.isdigit():
                screen_width = int(v)
        elif name == "screen_height":
            v = val.strip()
            if v.isdigit():
                screen_height = int(v)
        elif name == "bridge_group_id":
            v = val.strip()
            if v.isdigit() and int(v) > 0:
                bridge_group_id = int(v)
        elif name == "bridge_mode":
            low = val.strip().lower()
            if low in ("append", "new"):
                bridge_mode = low
        elif name == "stream":
            low = val.strip().lower()
            stream = low not in ("0", "false", "no")
        elif name == "continue_on_timeout":
            continue_on_timeout = val.strip().lower() in ("1", "true", "yes")

    ctype = request.content_type or ""
    if ctype.startswith("multipart/"):
        reader = await request.multipart()
        while True:
            part = await reader.next()
            if part is None:
                break
            name = part.name or ""
            if name in ("image", "images"):
                if cfg.max_images_per_turn > 0 and len(images) >= cfg.max_images_per_turn:
                    raise web.HTTPBadRequest(
                        text=json.dumps(
                            {
                                "status": "error",
                                "error": f"单轮最多上传 {cfg.max_images_per_turn} 张连续截图",
                            },
                            ensure_ascii=False,
                        ),
                        content_type="application/json",
                    )
                buf = bytearray()
                while True:
                    chunk = await part.read_chunk(65536)
                    if not chunk:
                        break
                    buf.extend(chunk)
                    if len(buf) > cfg.max_image_bytes:
                        raise web.HTTPRequestEntityTooLarge(
                            max_size=cfg.max_image_bytes,
                            actual_size=len(buf),
                            text=json.dumps(
                                {
                                    "status": "error",
                                    "error": f"单张图片超过上限 ({cfg.max_image_bytes // (1024 * 1024)} MB)",
                                },
                                ensure_ascii=False,
                            ),
                            content_type="application/json",
                        )
                    if total_img_bytes + len(buf) > cfg.max_total_image_bytes:
                        raise web.HTTPRequestEntityTooLarge(
                            max_size=cfg.max_total_image_bytes,
                            actual_size=total_img_bytes + len(buf),
                            text=json.dumps(
                                {
                                    "status": "error",
                                    "error": f"多张图片总大小超过上限 ({cfg.max_total_image_bytes // (1024 * 1024)} MB)",
                                },
                                ensure_ascii=False,
                            ),
                            content_type="application/json",
                        )
                if buf:
                    raw = bytes(buf)
                    images.append(raw)
                    total_img_bytes += len(raw)
            elif name in (
                "model",
                "extra_prompt",
                "session_id",
                "followup_text",
                "history_context",
                "close_session_id",
                "allow_tools",
                "auto_click",
                "screen_width",
                "screen_height",
                "bridge_group_id",
                "bridge_mode",
                "stream",
                "continue_on_timeout",
            ):
                _apply_field(name, await part.text())
            else:
                await part.release()
    elif ctype == "application/x-www-form-urlencoded":
        post = await request.post()
        for k, v in post.items():
            if isinstance(v, str):
                _apply_field(k, v)
    elif ctype == "application/json":
        try:
            body = await request.json()
        except Exception as exc:
            raise web.HTTPBadRequest(
                text=json.dumps({"status": "error", "error": "invalid json"}, ensure_ascii=False),
                content_type="application/json",
            ) from exc
        if isinstance(body, dict):
            for k, v in body.items():
                if v is not None:
                    _apply_field(str(k), str(v))
    else:
        raise web.HTTPBadRequest(
            text=json.dumps({"status": "error", "error": "expected multipart/form-data"}, ensure_ascii=False),
            content_type="application/json",
        )

    if not images and not ((session_id or history_context) and followup_text):
        raise web.HTTPBadRequest(
            text=json.dumps(
                {"status": "error", "error": "缺少 image 文件字段或追问文字内容"},
                ensure_ascii=False,
            ),
            content_type="application/json",
        )

    if model not in cfg.allowed_models:
        raise web.HTTPBadRequest(
            text=json.dumps(
                {
                    "status": "error",
                    "error": f"模型 '{model}' 不在允许列表中（允许: {', '.join(cfg.allowed_models)}）",
                    "allowed_models": list(cfg.allowed_models),
                },
                ensure_ascii=False,
            ),
            content_type="application/json",
        )

    for raw_img in images:
        try:
            detect_image_ext(raw_img)
        except QuizError as exc:
            raise web.HTTPBadRequest(
                text=json.dumps({"status": "error", "error": str(exc)}, ensure_ascii=False),
                content_type="application/json",
            ) from exc

    return {
        "image_bytes": images[0] if images else None,
        "images": images,
        "model": model,
        "extra_prompt": extra_prompt,
        "session_id": session_id,
        "followup_text": followup_text,
        "history_context": history_context,
        "close_session_id": close_session_id,
        "allow_tools": allow_tools,
        "auto_click": auto_click,
        "screen_width": screen_width,
        "screen_height": screen_height,
        "bridge_group_id": bridge_group_id,
        "bridge_mode": bridge_mode,
        "stream": stream,
        "continue_on_timeout": continue_on_timeout,
    }


async def _archive_result(
    archiver: BridgeArchiver,
    runner: QuizRunner,
    parsed: Dict[str, Any],
    final_res: Dict[str, Any],
) -> Dict[str, Any]:
    is_followup = bool(final_res.get("is_followup"))
    sid = str(final_res.get("session_id") or "")
    if is_followup and final_res.get("bridge_ctx"):
        followup_no = max(1, int(final_res.get("turn_index", 2)) - 1)
        bridge_info = await archiver.archive_followup(
            bridge_ctx=final_res["bridge_ctx"],
            followup_no=followup_no,
            kind=final_res.get("followup_kind") or "追问",
            user_text=parsed.get("followup_text") or "",
            model=final_res["model"],
            question=final_res["question"],
            answer=final_res["answer"],
            explanation=final_res["explanation"],
            raw_text=final_res["raw_text"],
        )
        if sid and bridge_info.get("local_path"):
            runner.set_session_bridge_ctx(sid, bridge_info)
        return bridge_info

    bridge_info = await archiver.archive_question(
        group_id=parsed["bridge_group_id"],
        mode=parsed["bridge_mode"],
        model=final_res["model"],
        question=final_res["question"] or parsed.get("followup_text", ""),
        answer=final_res["answer"],
        explanation=final_res["explanation"],
        raw_text=final_res["raw_text"],
    )
    if sid:
        runner.set_session_bridge_ctx(sid, bridge_info)
    return bridge_info


def _build_result_payload(final_res: Dict[str, Any], bridge_info: Dict[str, Any]) -> Dict[str, Any]:
    return {
        "model": final_res["model"],
        "question": final_res["question"],
        "answer": final_res["answer"],
        "explanation": final_res["explanation"],
        "raw_text": final_res["raw_text"],
        "duration_seconds": final_res["duration_seconds"],
        "warm_hit": final_res.get("warm_hit", False),
        "worker_turn": final_res.get("worker_turn", 1),
        "session_id": final_res.get("session_id", ""),
        "is_followup": bool(final_res.get("is_followup", False)),
        "turn_index": int(final_res.get("turn_index", 1)),
        "tool_calls_used": int(final_res.get("tool_calls_used", 0)),
        "auto_click": final_res.get("auto_click"),
        "usage": final_res["usage"],
        "bridge": bridge_info,
    }


async def handle_solve(request: web.Request) -> web.StreamResponse:
    cfg: ServerConfig = request.app["cfg"]
    if not _check_auth(request, cfg):
        return web.json_response({"status": "error", "error": "unauthorized"}, status=401)

    parsed = await _parse_solve_multipart(request, cfg)
    runner: QuizRunner = request.app["runner"]
    archiver: BridgeArchiver = request.app["archiver"]

    total_bytes = sum(len(b) for b in parsed["images"])
    logger.info(
        "solve start remote=%s model=%s imgs=%d bytes=%d followup=%s sid=%s hist_ctx=%d tools=%s stream=%s",
        request.remote,
        parsed["model"],
        len(parsed["images"]),
        total_bytes,
        bool(parsed["session_id"] or parsed["history_context"]),
        parsed["session_id"][:8] if parsed["session_id"] else "-",
        len(parsed["history_context"]),
        parsed["allow_tools"],
        parsed["stream"],
    )

    if not parsed["stream"]:
        final_res: Optional[Dict[str, Any]] = None
        try:
            async for ev in runner.solve_stream(
                image_bytes=parsed["image_bytes"],
                images=parsed["images"],
                model=parsed["model"],
                extra_prompt=parsed["extra_prompt"],
                session_id=parsed["session_id"],
                followup_text=parsed["followup_text"],
                history_context=parsed["history_context"],
                close_session_id=parsed["close_session_id"],
                allow_tools=parsed["allow_tools"],
                auto_click=parsed["auto_click"],
                screen_width=parsed["screen_width"],
                screen_height=parsed["screen_height"],
            ):
                if ev["type"] == "result":
                    final_res = ev
        except QuizError as exc:
            logger.warning("solve failed: %s", exc)
            return web.json_response({"status": "error", "error": str(exc)}, status=502)
        except Exception as exc:
            logger.exception("unexpected solve error")
            return web.json_response({"status": "error", "error": f"服务器内部错误: {exc}"}, status=500)

        if final_res is None:
            return web.json_response({"status": "error", "error": "未收到模型结果"}, status=502)

        bridge_info = await _archive_result(archiver, runner, parsed, final_res)
        logger.info(
            "solve done model=%s dur=%.2fs warm=%s turn=%s sid=%s idx=%s tools=%s bridge_ok=%s ref=%s",
            final_res["model"],
            final_res["duration_seconds"],
            final_res.get("warm_hit"),
            final_res.get("worker_turn"),
            final_res.get("session_id", "")[:8],
            final_res.get("turn_index"),
            final_res.get("tool_calls_used", 0),
            bridge_info.get("ok"),
            bridge_info.get("ref", ""),
        )
        return web.json_response({"status": "ok", **_build_result_payload(final_res, bridge_info)})

    resp = web.StreamResponse(
        status=200,
        headers={
            "Content-Type": "text/event-stream; charset=utf-8",
            "Cache-Control": "no-cache, no-transform",
            "Connection": "keep-alive",
            "X-Accel-Buffering": "no",
        },
    )
    await resp.prepare(request)

    if parsed["continue_on_timeout"]:
        task_mgr: SolveTaskManager = request.app["tasks"]
        soft_sec = float(cfg.timeout_sec)
        hard_sec = float(max(cfg.timeout_sec, cfg.bg_hard_timeout_sec))
        task = task_mgr.start_task(
            parsed=parsed,
            runner=runner,
            archiver=archiver,
            archive_fn=_archive_result,
            build_payload_fn=_build_result_payload,
            soft_timeout_sec=soft_sec,
            hard_timeout_sec=hard_sec,
        )
        q = task_mgr.subscribe(task)
        soft_sent = False
        heartbeat_sec = min(15.0, max(0.2, soft_sec))
        try:
            await resp.write(
                _format_sse(
                    "task",
                    {
                        "task_id": task.task_id,
                        "soft_timeout_sec": soft_sec,
                        "hard_timeout_sec": hard_sec,
                    },
                )
            )
            while True:
                now = time.monotonic()
                wait_s = heartbeat_sec
                if not soft_sent:
                    rem_soft = (task.started_monotonic + soft_sec) - now
                    if rem_soft <= 0:
                        soft_sent = True
                        elapsed = round(now - task.started_monotonic, 1)
                        await resp.write(
                            _format_sse(
                                "soft_timeout",
                                {
                                    "task_id": task.task_id,
                                    "elapsed_seconds": elapsed,
                                    "message": f"答题已超过 {int(round(soft_sec))}s，仍在后台继续运行（完成后自动写入历史；未点击重试将自动显示）",
                                },
                            )
                        )
                    else:
                        wait_s = min(wait_s, max(0.05, rem_soft))
                try:
                    item = await asyncio.wait_for(q.get(), timeout=wait_s)
                except asyncio.TimeoutError:
                    now = time.monotonic()
                    if not soft_sent and (now - task.started_monotonic) >= soft_sec:
                        soft_sent = True
                        elapsed = round(now - task.started_monotonic, 1)
                        await resp.write(
                            _format_sse(
                                "soft_timeout",
                                {
                                    "task_id": task.task_id,
                                    "elapsed_seconds": elapsed,
                                    "message": f"答题已超过 {int(round(soft_sec))}s，仍在后台继续运行（完成后自动写入历史；未点击重试将自动显示）",
                                },
                            )
                        )
                    else:
                        await resp.write(b": keepalive\n\n")
                    continue

                if item is None:
                    break
                ev_name, ev_payload = item
                await resp.write(_format_sse(ev_name, ev_payload))
        except (ConnectionResetError, asyncio.CancelledError):
            logger.info(
                "client disconnected from bg-enabled task=%s; task continues in background",
                task.task_id,
            )
        finally:
            task_mgr.unsubscribe(task, q)
            try:
                await resp.write_eof()
            except Exception:
                pass
        return resp

    stream_gen = runner.solve_stream(
        image_bytes=parsed["image_bytes"],
        images=parsed["images"],
        model=parsed["model"],
        extra_prompt=parsed["extra_prompt"],
        session_id=parsed["session_id"],
        followup_text=parsed["followup_text"],
        history_context=parsed["history_context"],
        close_session_id=parsed["close_session_id"],
        allow_tools=parsed["allow_tools"],
        auto_click=parsed["auto_click"],
        screen_width=parsed["screen_width"],
        screen_height=parsed["screen_height"],
    )
    try:
        final_res = None
        async for ev in stream_gen:
            etype = ev["type"]
            if etype == "status":
                await resp.write(_format_sse("status", {"stage": ev["stage"], "message": ev["message"]}))
            elif etype == "delta":
                await resp.write(_format_sse("delta", {"text": ev["text"]}))
            elif etype == "result":
                final_res = ev

        if final_res is None:
            await resp.write(_format_sse("error", {"error": "未收到模型结果"}))
        else:
            await resp.write(
                _format_sse(
                    "status",
                    {"stage": "archiving", "message": "正在保存记录至 logai Bridge…"},
                )
            )
            bridge_info = await _archive_result(archiver, runner, parsed, final_res)
            logger.info(
                "solve stream done model=%s dur=%.2fs warm=%s turn=%s sid=%s idx=%s tools=%s bridge_ok=%s ref=%s",
                final_res["model"],
                final_res["duration_seconds"],
                final_res.get("warm_hit"),
                final_res.get("worker_turn"),
                final_res.get("session_id", "")[:8],
                final_res.get("turn_index"),
                final_res.get("tool_calls_used", 0),
                bridge_info.get("ok"),
                bridge_info.get("ref", ""),
            )
            await resp.write(_format_sse("done", _build_result_payload(final_res, bridge_info)))
    except (ConnectionResetError, asyncio.CancelledError):
        logger.info("client disconnected during solve; cancelling model turn")
    except QuizError as exc:
        logger.warning("solve stream failed: %s", exc)
        try:
            await resp.write(_format_sse("error", {"error": str(exc)}))
        except Exception:
            pass
    except Exception as exc:
        logger.exception("unexpected solve stream error")
        try:
            await resp.write(_format_sse("error", {"error": f"服务器内部错误: {exc}"}))
        except Exception:
            pass
    finally:
        await stream_gen.aclose()
        try:
            await resp.write_eof()
        except Exception:
            pass

    return resp


async def handle_solve_task_status(request: web.Request) -> web.Response:
    cfg: ServerConfig = request.app["cfg"]
    if not _check_auth(request, cfg):
        return web.json_response({"status": "error", "error": "unauthorized"}, status=401)
    task_id = (request.match_info.get("task_id") or "").strip()
    task_mgr: SolveTaskManager = request.app["tasks"]
    snap = task_mgr.get_snapshot(task_id)
    if snap is None:
        return web.json_response({"status": "error", "error": "task not found or expired"}, status=404)
    return web.json_response(snap)


async def _on_startup(app: web.Application) -> None:
    runner: QuizRunner = app["runner"]
    runner.start_background_tasks()


async def _on_cleanup(app: web.Application) -> None:
    task_mgr: SolveTaskManager = app["tasks"]
    await task_mgr.shutdown()
    runner: QuizRunner = app["runner"]
    await runner.shutdown()


def create_app(cfg: Optional[ServerConfig] = None) -> web.Application:
    cfg = cfg or load_config()
    os.makedirs(cfg.updates_dir, exist_ok=True)
    app = web.Application(client_max_size=cfg.max_total_image_bytes + 2 * 1024 * 1024)
    app["cfg"] = cfg
    app["runner"] = QuizRunner(cfg)
    app["archiver"] = BridgeArchiver(cfg)
    app["tasks"] = SolveTaskManager(persist_dir=os.path.join(cfg.records_dir, "tasks"))
    app.on_startup.append(_on_startup)
    app.on_cleanup.append(_on_cleanup)

    app.router.add_get("/health", handle_health)
    app.router.add_get("/api/models", handle_models)
    app.router.add_post("/api/warmup", handle_warmup)
    app.router.add_post("/api/solve", handle_solve)
    app.router.add_get("/api/solve/task/{task_id}", handle_solve_task_status)
    app.router.add_post("/api/session/close", handle_session_close)
    app.router.add_get("/api/app/latest", handle_app_latest)
    app.router.add_get("/api/app/download/{filename}", handle_app_download)
    return app


def main() -> None:
    cfg = load_config()
    logger.info(
        "Starting SnapQuiz v1.5.6 server on %s:%d | default_model=%s | models=%d | agy_max_turns=%d | codex_max_turns=%d | tool_policy=%s | bridge_group=%d (%s)",
        cfg.bind_host,
        cfg.bind_port,
        cfg.default_model,
        len(cfg.allowed_models),
        cfg.agy_max_turns,
        cfg.codex_max_turns,
        cfg.tool_policy,
        cfg.default_bridge_group_id,
        cfg.default_bridge_mode,
    )
    web.run_app(create_app(cfg), host=cfg.bind_host, port=cfg.bind_port, access_log=None)


if __name__ == "__main__":
    main()

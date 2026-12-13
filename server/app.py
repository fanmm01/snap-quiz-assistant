"""SnapQuiz aiohttp HTTP + SSE server."""

from __future__ import annotations

import asyncio
import hmac
import json
import logging
import sys
from typing import Any, Dict, Optional

from aiohttp import web

from agy_runner import AgyQuizRunner, AgyRunnerError, detect_image_ext
from bridge_archiver import BridgeArchiver
from config import ServerConfig, load_config


logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(message)s",
    stream=sys.stdout,
)
logger = logging.getLogger("snapquiz")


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
    return web.json_response(
        {
            "status": "ok",
            "service": "snap-quiz-server",
            "default_model": cfg.default_model,
            "allowed_models": list(cfg.allowed_models),
        }
    )


async def handle_models(request: web.Request) -> web.Response:
    cfg: ServerConfig = request.app["cfg"]
    if not _check_auth(request, cfg):
        return web.json_response({"status": "error", "error": "unauthorized"}, status=401)
    return web.json_response(
        {
            "status": "ok",
            "default_model": cfg.default_model,
            "models": [
                {"id": mid, "label": cfg.model_label(mid)}
                for mid in cfg.allowed_models
            ],
            "default_bridge_group_id": cfg.default_bridge_group_id,
            "default_bridge_mode": cfg.default_bridge_mode,
        }
    )


async def _parse_solve_multipart(
    request: web.Request,
    cfg: ServerConfig,
) -> Dict[str, Any]:
    if not request.content_type.startswith("multipart/"):
        raise web.HTTPBadRequest(
            text=json.dumps({"status": "error", "error": "expected multipart/form-data"}, ensure_ascii=False),
            content_type="application/json",
        )

    reader = await request.multipart()
    image_bytes: Optional[bytes] = None
    model = cfg.default_model
    extra_prompt = ""
    bridge_group_id = cfg.default_bridge_group_id
    bridge_mode = cfg.default_bridge_mode
    stream = True

    while True:
        part = await reader.next()
        if part is None:
            break
        name = part.name or ""
        if name == "image":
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
                                "error": f"图片超过上限 ({cfg.max_image_bytes // (1024 * 1024)} MB)",
                            },
                            ensure_ascii=False,
                        ),
                        content_type="application/json",
                    )
            image_bytes = bytes(buf)
        elif name == "model":
            val = (await part.text()).strip()
            if val:
                model = val
        elif name == "extra_prompt":
            extra_prompt = (await part.text()).strip()
        elif name == "bridge_group_id":
            val = (await part.text()).strip()
            if val.isdigit() and int(val) > 0:
                bridge_group_id = int(val)
        elif name == "bridge_mode":
            val = (await part.text()).strip().lower()
            if val in ("append", "new"):
                bridge_mode = val
        elif name == "stream":
            val = (await part.text()).strip().lower()
            stream = val not in ("0", "false", "no")

    if not image_bytes:
        raise web.HTTPBadRequest(
            text=json.dumps({"status": "error", "error": "缺少 image 文件字段"}, ensure_ascii=False),
            content_type="application/json",
        )

    if model not in cfg.allowed_models:
        raise web.HTTPBadRequest(
            text=json.dumps(
                {
                    "status": "error",
                    "error": f"模型 '{model}' 不在允许列表中（当前限定: {', '.join(cfg.allowed_models)}）",
                    "allowed_models": list(cfg.allowed_models),
                },
                ensure_ascii=False,
            ),
            content_type="application/json",
        )

    # Validate magic bytes before opening SSE stream
    try:
        detect_image_ext(image_bytes)
    except AgyRunnerError as exc:
        raise web.HTTPBadRequest(
            text=json.dumps({"status": "error", "error": str(exc)}, ensure_ascii=False),
            content_type="application/json",
        ) from exc

    return {
        "image_bytes": image_bytes,
        "model": model,
        "extra_prompt": extra_prompt,
        "bridge_group_id": bridge_group_id,
        "bridge_mode": bridge_mode,
        "stream": stream,
    }


async def handle_solve(request: web.Request) -> web.StreamResponse:
    cfg: ServerConfig = request.app["cfg"]
    if not _check_auth(request, cfg):
        return web.json_response({"status": "error", "error": "unauthorized"}, status=401)

    parsed = await _parse_solve_multipart(request, cfg)
    runner: AgyQuizRunner = request.app["runner"]
    archiver: BridgeArchiver = request.app["archiver"]

    logger.info(
        "solve start remote=%s model=%s bytes=%d bridge_group=%d mode=%s stream=%s",
        request.remote,
        parsed["model"],
        len(parsed["image_bytes"]),
        parsed["bridge_group_id"],
        parsed["bridge_mode"],
        parsed["stream"],
    )

    if not parsed["stream"]:
        final_res: Optional[Dict[str, Any]] = None
        try:
            async for ev in runner.solve_stream(
                image_bytes=parsed["image_bytes"],
                model=parsed["model"],
                extra_prompt=parsed["extra_prompt"],
            ):
                if ev["type"] == "result":
                    final_res = ev
        except AgyRunnerError as exc:
            logger.warning("solve failed: %s", exc)
            return web.json_response({"status": "error", "error": str(exc)}, status=502)
        except Exception as exc:
            logger.exception("unexpected solve error")
            return web.json_response({"status": "error", "error": f"服务器内部错误: {exc}"}, status=500)

        if final_res is None:
            return web.json_response({"status": "error", "error": "未收到模型结果"}, status=502)

        bridge_info = await archiver.archive_question(
            group_id=parsed["bridge_group_id"],
            mode=parsed["bridge_mode"],
            model=final_res["model"],
            question=final_res["question"],
            answer=final_res["answer"],
            explanation=final_res["explanation"],
            raw_text=final_res["raw_text"],
        )
        logger.info(
            "solve done model=%s dur=%.2fs bridge_ok=%s ref=%s",
            final_res["model"],
            final_res["duration_seconds"],
            bridge_info.get("ok"),
            bridge_info.get("ref", ""),
        )
        return web.json_response(
            {
                "status": "ok",
                "model": final_res["model"],
                "question": final_res["question"],
                "answer": final_res["answer"],
                "explanation": final_res["explanation"],
                "raw_text": final_res["raw_text"],
                "duration_seconds": final_res["duration_seconds"],
                "usage": final_res["usage"],
                "bridge": bridge_info,
            }
        )

    # SSE streaming response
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

    stream_gen = runner.solve_stream(
        image_bytes=parsed["image_bytes"],
        model=parsed["model"],
        extra_prompt=parsed["extra_prompt"],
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
                    {"stage": "archiving", "message": "正在保存题目至 logai Bridge…"},
                )
            )
            bridge_info = await archiver.archive_question(
                group_id=parsed["bridge_group_id"],
                mode=parsed["bridge_mode"],
                model=final_res["model"],
                question=final_res["question"],
                answer=final_res["answer"],
                explanation=final_res["explanation"],
                raw_text=final_res["raw_text"],
            )
            logger.info(
                "solve stream done model=%s dur=%.2fs bridge_ok=%s ref=%s",
                final_res["model"],
                final_res["duration_seconds"],
                bridge_info.get("ok"),
                bridge_info.get("ref", ""),
            )
            await resp.write(
                _format_sse(
                    "done",
                    {
                        "model": final_res["model"],
                        "question": final_res["question"],
                        "answer": final_res["answer"],
                        "explanation": final_res["explanation"],
                        "raw_text": final_res["raw_text"],
                        "duration_seconds": final_res["duration_seconds"],
                        "usage": final_res["usage"],
                        "bridge": bridge_info,
                    },
                )
            )
    except (ConnectionResetError, asyncio.CancelledError):
        logger.info("client disconnected during solve; cancelling agy subprocess")
    except AgyRunnerError as exc:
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


def create_app(cfg: Optional[ServerConfig] = None) -> web.Application:
    cfg = cfg or load_config()
    app = web.Application(client_max_size=cfg.max_image_bytes + 1024 * 1024)
    app["cfg"] = cfg
    app["runner"] = AgyQuizRunner(cfg)
    app["archiver"] = BridgeArchiver(cfg)
    app.router.add_get("/health", handle_health)
    app.router.add_get("/api/models", handle_models)
    app.router.add_post("/api/solve", handle_solve)
    return app


def main() -> None:
    cfg = load_config()
    logger.info(
        "Starting SnapQuiz server on %s:%d | default_model=%s | allowed=%s | bridge_group=%d (%s)",
        cfg.bind_host,
        cfg.bind_port,
        cfg.default_model,
        ",".join(cfg.allowed_models),
        cfg.default_bridge_group_id,
        cfg.default_bridge_mode,
    )
    web.run_app(create_app(cfg), host=cfg.bind_host, port=cfg.bind_port, access_log=None)


if __name__ == "__main__":
    main()

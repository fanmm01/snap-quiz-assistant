"""Configuration for SnapQuiz backend server."""

from __future__ import annotations

import os
import re
from dataclasses import dataclass
from typing import Dict, Tuple
from urllib.parse import urlsplit


MODEL_META: Dict[str, Tuple[str, str]] = {
    "gemini-4-neon-low": ("Gemini 4 Neon (Low / 极速)", "Neon低"),
    "gemini-4-neon-medium": ("Gemini 4 Neon (Medium / 推荐默认)", "Neon中"),
    "gemini-4-neon-high": ("Gemini 4 Neon (High / 深度)", "Neon高"),
    "gemini-4-neon-xhigh": ("Gemini 4 Neon (XHigh / 难题)", "Neon极高"),
    "gemini-4-hydrogen-low": ("Gemini 4 Hydrogen (Low)", "H2低"),
    "gemini-4-hydrogen-medium": ("Gemini 4 Hydrogen (Medium)", "H2中"),
    "gemini-4-hydrogen-high": ("Gemini 4 Hydrogen (High)", "H2高"),
    "gemini-4-hydrogen-xhigh": ("Gemini 4 Hydrogen (XHigh)", "H2极高"),
    "gemini-4-carbon-low": ("Gemini 4 Carbon (Low)", "Carbon低"),
    "gemini-4-carbon-medium": ("Gemini 4 Carbon (Medium)", "Carbon中"),
    "gemini-4-carbon-high": ("Gemini 4 Carbon (High)", "Carbon高"),
    "claude-sonnet-5-5-low": ("Claude Sonnet 5.5 (Low)", "Sonnet低"),
    "claude-sonnet-5-5-medium": ("Claude Sonnet 5.5 (Medium)", "Sonnet中"),
    "claude-sonnet-5-5-high": ("Claude Sonnet 5.5 (High)", "Sonnet高"),
    "claude-opus-5-5-low": ("Claude Opus 5.5 (Low)", "Opus低"),
    "claude-opus-5-5-medium": ("Claude Opus 5.5 (Medium)", "Opus中"),
    "claude-opus-5-5-high": ("Claude Opus 5.5 (High)", "Opus高"),
}

DEFAULT_ALLOWED_MODELS_CSV = (
    "gemini-4-neon-low,"
    "gemini-4-neon-medium,"
    "gemini-4-neon-high,"
    "gemini-4-neon-xhigh,"
    "gemini-4-hydrogen-medium,"
    "gemini-4-hydrogen-high,"
    "gemini-4-carbon-medium,"
    "claude-sonnet-5-5-medium,"
    "claude-opus-5-5-medium"
)


EFFORTS = {
    "minimal": "极低", "low": "低", "medium": "中", "high": "高",
    "xhigh": "极高", "max": "最大", "ultra": "超强", "persistent": "持续",
}


def codex_spec(model_id: str) -> Tuple[str, str]:
    _, name, *rest = model_id.split(":")
    effort = rest[0] if rest else ""
    if not re.fullmatch(r"[A-Za-z0-9_.-]+", name) or (rest and (len(rest) != 1 or effort not in EFFORTS)):
        raise ValueError(f"无效的 Codex 模型配置 {model_id}")
    return name, effort


def _parse_allowed_models(raw: str, default_model: str) -> Tuple[str, ...]:
    items = [m.strip() for m in (raw or "").split(",") if m.strip()]
    if not items:
        return (default_model,)
    seen = set()
    ordered = []
    for item in items:
        if item not in seen:
            seen.add(item)
            ordered.append(item)
    if default_model not in seen:
        ordered.insert(0, default_model)
    return tuple(ordered)


@dataclass(frozen=True)
class ServerConfig:
    bind_host: str
    bind_port: int
    api_token: str
    default_model: str
    allowed_models: Tuple[str, ...]
    agy_bin: str
    agy_user: str
    agy_home: str
    work_subdir: str
    max_concurrency: int
    timeout_sec: int
    bg_hard_timeout_sec: int
    max_bg_overflow_per_engine: int
    max_image_bytes: int
    max_images_per_turn: int
    max_total_image_bytes: int
    worker_max_turns: int
    worker_idle_sec: int
    agy_max_turns: int
    codex_max_turns: int
    tool_policy: str
    max_tool_calls_per_turn: int
    session_idle_sec: int
    max_active_sessions: int
    logai_base_url: str
    logai_bridge_token: str
    default_bridge_group_id: int
    default_bridge_mode: str
    records_dir: str
    updates_dir: str

    codex_bin: str
    codex_user: str
    codex_home: str
    codex_url: str
    codex_token: str

    def model_label(self, model_id: str) -> str:
        if model_id.startswith("codex:"):
            name, effort = codex_spec(model_id)
            return f"Codex · {name}" + (f" ({effort})" if effort else "")
        meta = MODEL_META.get(model_id)
        return meta[0] if meta else model_id

    def model_short_label(self, model_id: str) -> str:
        if model_id.startswith("codex:"):
            name, effort = codex_spec(model_id)
            names = {codex_spec(m)[0] for m in self.allowed_models if m.startswith("codex:")}
            return ("Codex" if len(names) == 1 else name.removeprefix("gpt-")) + EFFORTS.get(effort, "")
        meta = MODEL_META.get(model_id)
        return meta[1] if meta else model_id[:10]


def load_config() -> ServerConfig:
    default_model = os.getenv("SNAPQUIZ_DEFAULT_MODEL", "gemini-4-neon-medium").strip() or "gemini-4-neon-medium"
    allowed_models = _parse_allowed_models(
        os.getenv("SNAPQUIZ_ALLOWED_MODELS", DEFAULT_ALLOWED_MODELS_CSV),
        default_model,
    )
    extras = ["codex:" + m.strip() for m in os.getenv("SNAPQUIZ_CODEX_MODELS", "").split(",") if m.strip()]
    allowed_models = tuple(dict.fromkeys((*allowed_models, *extras)))
    for model in allowed_models:
        if model.startswith("codex:"):
            codex_spec(model)
    url = os.getenv("SNAPQUIZ_CODEX_URL", "").strip()
    token = os.getenv("SNAPQUIZ_CODEX_TOKEN", "").strip()
    if url:
        addr = urlsplit(url)
        local = addr.hostname in ("localhost", "127.0.0.1", "::1")
        if not addr.hostname or addr.username or addr.query or not (
            (addr.scheme == "wss" and token) or (local and addr.scheme == "ws")
        ):
            raise ValueError("Codex 跨机连接需要 wss 和 SNAPQUIZ_CODEX_TOKEN")
    bridge_mode = os.getenv("SNAPQUIZ_BRIDGE_MODE", "append").strip().lower()
    if bridge_mode not in ("append", "new"):
        bridge_mode = "append"

    tool_policy = os.getenv("SNAPQUIZ_TOOL_POLICY", "sandboxed").strip().lower()
    if tool_policy not in ("sandboxed", "disabled"):
        tool_policy = "sandboxed"

    max_image_bytes = max(512 * 1024, int(os.getenv("SNAPQUIZ_MAX_IMAGE_BYTES", str(8 * 1024 * 1024))))
    # 0 = unlimited pages per turn (supports ultra-long multi-page questions); positive env value still enforces a custom cap
    max_images_per_turn = max(0, int(os.getenv("SNAPQUIZ_MAX_IMAGES_PER_TURN", "0")))
    max_total_image_bytes = max(
        max_image_bytes,
        int(os.getenv("SNAPQUIZ_MAX_TOTAL_IMAGE_BYTES", str(max_image_bytes * 16))),
    )

    return ServerConfig(
        codex_bin=os.getenv("SNAPQUIZ_CODEX_BIN", "/usr/local/bin/codex"),
        codex_user=os.getenv("SNAPQUIZ_CODEX_USER", "snapquiz-codex"),
        codex_home=os.getenv("SNAPQUIZ_CODEX_HOME", "/var/lib/snapquiz-codex"),
        codex_url=url,
        codex_token=token,
        bind_host=os.getenv("SNAPQUIZ_HOST", "0.0.0.0").strip() or "0.0.0.0",
        bind_port=int(os.getenv("SNAPQUIZ_PORT", "18765")),
        api_token=os.getenv("SNAPQUIZ_API_TOKEN", "").strip(),
        default_model=default_model,
        allowed_models=allowed_models,
        agy_bin=os.getenv("SNAPQUIZ_AGY_BIN", "/root/.local/bin/agy").strip(),
        agy_user=os.getenv("SNAPQUIZ_AGY_USER", "logai-agy").strip(),
        agy_home=os.getenv("SNAPQUIZ_AGY_HOME", "/var/lib/logai-agy").strip(),
        work_subdir=os.getenv("SNAPQUIZ_WORK_SUBDIR", "snapquiz-work").strip() or "snapquiz-work",
        max_concurrency=max(1, int(os.getenv("SNAPQUIZ_MAX_CONCURRENCY", "2"))),
        timeout_sec=max(30, int(os.getenv("SNAPQUIZ_TIMEOUT_SEC", "150"))),
        bg_hard_timeout_sec=max(
            max(30, int(os.getenv("SNAPQUIZ_TIMEOUT_SEC", "150"))),
            int(os.getenv("SNAPQUIZ_BG_TIMEOUT_SEC", "900")),
        ),
        max_bg_overflow_per_engine=max(0, min(4, int(os.getenv("SNAPQUIZ_MAX_BG_OVERFLOW", "1")))),
        max_image_bytes=max_image_bytes,
        max_images_per_turn=max_images_per_turn,
        max_total_image_bytes=max_total_image_bytes,
        worker_max_turns=max(1, int(os.getenv("SNAPQUIZ_WORKER_MAX_TURNS", "6"))),
        worker_idle_sec=max(60, int(os.getenv("SNAPQUIZ_WORKER_IDLE_SEC", "900"))),
        agy_max_turns=max(1, int(os.getenv("SNAPQUIZ_AGY_MAX_TURNS", "100"))),
        codex_max_turns=max(1, int(os.getenv("SNAPQUIZ_CODEX_MAX_TURNS", "100"))),
        tool_policy=tool_policy,
        max_tool_calls_per_turn=max(1, int(os.getenv("SNAPQUIZ_MAX_TOOL_CALLS_PER_TURN", "6"))),
        session_idle_sec=max(60, int(os.getenv("SNAPQUIZ_SESSION_IDLE_SEC", "900"))),
        max_active_sessions=max(1, int(os.getenv("SNAPQUIZ_MAX_ACTIVE_SESSIONS", "3"))),
        logai_base_url=os.getenv("SNAPQUIZ_LOGAI_BASE", "http://127.0.0.1:8000").strip().rstrip("/"),
        logai_bridge_token=os.getenv("SNAPQUIZ_LOGAI_BRIDGE_TOKEN", "").strip(),
        default_bridge_group_id=int(os.getenv("SNAPQUIZ_BRIDGE_GROUP_ID", "0")),
        default_bridge_mode=bridge_mode,
        records_dir=os.getenv("SNAPQUIZ_RECORDS_DIR", "/opt/snap-quiz-server/records").strip(),
        updates_dir=os.getenv("SNAPQUIZ_UPDATES_DIR", "/opt/snap-quiz-server/updates").strip(),
    )

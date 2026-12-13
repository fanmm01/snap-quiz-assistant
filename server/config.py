"""Configuration for SnapQuiz backend server."""

from __future__ import annotations

import os
from dataclasses import dataclass
from typing import Dict, Tuple


MODEL_META: Dict[str, Tuple[str, str]] = {
    "gemini-4-neon-low": ("Gemini 4 Neon (Low / 极速)", "Neon低"),
    "gemini-4-neon-medium": ("Gemini 4 Neon (Medium / 推荐默认)", "Neon中"),
    "gemini-4-neon-high": ("Gemini 4 Neon (High / 深度)", "Neon高"),
    "gemini-4-neon-xhigh": ("Gemini 4 Neon (XHigh / 难题)", "Neon极高"),
    "gemini-4-hydrogen-low": ("Gemini 4 Hydrogen (Low)", "H2低"),
    "gemini-4-hydrogen-medium": ("Gemini 4 Hydrogen (Medium)", "H2中"),
    "gemini-4-hydrogen-high": ("Gemini 4 Hydrogen (High)", "H2高"),
    "gemini-4-carbon-medium": ("Gemini 4 Carbon (Medium)", "Carbon中"),
    "gemini-4-carbon-high": ("Gemini 4 Carbon (High)", "Carbon高"),
    "claude-sonnet-5-5-medium": ("Claude Sonnet 5.5 (Medium)", "Sonnet中"),
    "claude-sonnet-5-5-high": ("Claude Sonnet 5.5 (High)", "Sonnet高"),
    "claude-opus-5-5-medium": ("Claude Opus 5.5 (Medium)", "Opus中"),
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
    max_image_bytes: int
    worker_max_turns: int
    worker_idle_sec: int
    logai_base_url: str
    logai_bridge_token: str
    default_bridge_group_id: int
    default_bridge_mode: str
    records_dir: str
    updates_dir: str

    def model_label(self, model_id: str) -> str:
        meta = MODEL_META.get(model_id)
        return meta[0] if meta else model_id

    def model_short_label(self, model_id: str) -> str:
        meta = MODEL_META.get(model_id)
        return meta[1] if meta else model_id[:10]


def load_config() -> ServerConfig:
    default_model = os.getenv("SNAPQUIZ_DEFAULT_MODEL", "gemini-4-neon-medium").strip() or "gemini-4-neon-medium"
    allowed_models = _parse_allowed_models(
        os.getenv("SNAPQUIZ_ALLOWED_MODELS", DEFAULT_ALLOWED_MODELS_CSV),
        default_model,
    )
    bridge_mode = os.getenv("SNAPQUIZ_BRIDGE_MODE", "append").strip().lower()
    if bridge_mode not in ("append", "new"):
        bridge_mode = "append"

    return ServerConfig(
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
        timeout_sec=max(30, int(os.getenv("SNAPQUIZ_TIMEOUT_SEC", "120"))),
        max_image_bytes=max(512 * 1024, int(os.getenv("SNAPQUIZ_MAX_IMAGE_BYTES", str(8 * 1024 * 1024)))),
        worker_max_turns=max(1, int(os.getenv("SNAPQUIZ_WORKER_MAX_TURNS", "6"))),
        worker_idle_sec=max(60, int(os.getenv("SNAPQUIZ_WORKER_IDLE_SEC", "900"))),
        logai_base_url=os.getenv("SNAPQUIZ_LOGAI_BASE", "http://127.0.0.1:8000").strip().rstrip("/"),
        logai_bridge_token=os.getenv("SNAPQUIZ_LOGAI_BRIDGE_TOKEN", "").strip(),
        default_bridge_group_id=int(os.getenv("SNAPQUIZ_BRIDGE_GROUP_ID", "0")),
        default_bridge_mode=bridge_mode,
        records_dir=os.getenv("SNAPQUIZ_RECORDS_DIR", "/opt/snap-quiz-server/records").strip(),
        updates_dir=os.getenv("SNAPQUIZ_UPDATES_DIR", "/opt/snap-quiz-server/updates").strip(),
    )

"""Route whitelisted model IDs while preserving the Android API."""
import asyncio

from agy_runner import AgyQuizRunner
from codex_runner import CodexQuizRunner
from config import ServerConfig
from quiz_common import QuizError


class QuizRunner:
    def __init__(self, cfg: ServerConfig):
        self.cfg = cfg
        self.agy = AgyQuizRunner(cfg)
        self.codex = CodexQuizRunner(cfg)

    def engine(self, model):
        if model not in self.cfg.allowed_models:
            raise QuizError("模型不在允许列表中")
        return self.codex if model.startswith("codex:") else self.agy

    def warm_status(self):
        return self.engine(self.cfg.default_model).warm_status()

    def workers(self):
        return {"agy": self.agy.warm_status(), "codex": self.codex.warm_status()}

    def start_background_tasks(self):
        self.agy.start_background_tasks()

    async def shutdown(self):
        await asyncio.gather(self.agy.shutdown(), self.codex.shutdown())

    async def ensure_warm(self, model):
        return await self.engine(model).ensure_warm(model)

    def solve_stream(self, image_bytes, model, extra_prompt=""):
        return self.engine(model).solve_stream(image_bytes, model, extra_prompt)

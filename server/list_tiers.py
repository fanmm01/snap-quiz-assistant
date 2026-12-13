"""Print candidate env entries for review. Does not change the service."""
from config import MODEL_META, EFFORTS, load_config
from codex_runner import CodexQuizRunner
import asyncio


async def image_models():
    runner = CodexQuizRunner(load_config())
    try:
        await runner._connect()
        cursor = None
        while True:
            page = await runner._rpc("model/list", {"cursor": cursor})
            for model in page["data"]:
                if "image" in model.get("inputModalities", []):
                    yield model
            cursor = page.get("nextCursor")
            if not cursor:
                return
    finally:
        await runner.shutdown()


async def main():
    options = []
    async for model in image_models():
        for entry in model["supportedReasoningEfforts"]:
            effort = entry["reasoningEffort"]
            if effort in EFFORTS:
                options.append(model["model"] + ":" + effort)
    if not options:
        raise RuntimeError("未找到支持图像和推理分档的 Codex 模型")
    print("SNAPQUIZ_ALLOWED_MODELS=" + ",".join(MODEL_META))
    print("SNAPQUIZ_CODEX_MODELS=" + ",".join(dict.fromkeys(options)))


if __name__ == "__main__":
    asyncio.run(main())

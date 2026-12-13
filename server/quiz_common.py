"""Shared screenshot validation and answer format."""
import re
from typing import Dict, Tuple


class QuizError(RuntimeError):
    """Safe to display to the client."""


_SAFE_PROXY_ENV_KEYS = (
    "HTTP_PROXY",
    "HTTPS_PROXY",
    "ALL_PROXY",
    "NO_PROXY",
    "http_proxy",
    "https_proxy",
    "all_proxy",
    "no_proxy",
)

_SECTION_RE = re.compile(
    r"(?:^|\n)\s*(?:#{1,3}\s*)?(?:\*{1,2})?【\s*(题目|答案|解析)\s*】(?:\*{1,2})?\s*[:：]?\s*",
    re.MULTILINE,
)


def detect_image_ext(data: bytes) -> str:
    """Detect image file extension from magic bytes."""
    if len(data) < 12:
        raise QuizError("上传的图片数据过小或已损坏")
    if data.startswith(b"\x89PNG\r\n\x1a\n"):
        return ".png"
    if data.startswith(b"\xff\xd8\xff"):
        return ".jpg"
    if data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return ".webp"
    if data.startswith((b"GIF87a", b"GIF89a")):
        return ".gif"
    raise QuizError("不支持的图片格式（仅支持 JPEG / PNG / WebP / GIF）")


def parse_quiz_sections(raw_text: str) -> Tuple[str, str, str]:
    """Split structured 【题目】/【答案】/【解析】 output with resilient fallbacks."""
    text = (raw_text or "").strip()
    if not text:
        return "", "", ""

    matches = list(_SECTION_RE.finditer(text))
    if not matches:
        lines = [ln.strip() for ln in text.splitlines() if ln.strip()]
        first = lines[0] if lines else text[:120]
        return "", first, text

    buckets: Dict[str, str] = {}
    for idx, m in enumerate(matches):
        key = m.group(1)
        start = m.end()
        end = matches[idx + 1].start() if idx + 1 < len(matches) else len(text)
        val = text[start:end].strip()
        if key in buckets and buckets[key]:
            buckets[key] = buckets[key] + "\n" + val
        else:
            buckets[key] = val

    question = buckets.get("题目", "").strip()
    answer = buckets.get("答案", "").strip()
    explanation = buckets.get("解析", "").strip()

    if not answer and not explanation:
        return question, text[:120], text
    if not answer:
        first_line = (explanation.splitlines() or [text])[0].strip()
        answer = first_line[:160]
    return question, answer, explanation


def extra_instructions(extra_prompt: str) -> str:
    extra_block = ""
    if extra_prompt and extra_prompt.strip():
        extra_block = f"\n[用户补充要求]\n{extra_prompt.strip()[:400]}\n"

    return extra_block


def answer_instructions(extra_prompt: str) -> str:
    extra_block = extra_instructions(extra_prompt)
    return (
        "你的回答既会实时显示在手机悬浮窗中，也会自动归档保存到用户的 logai Bridge 题库文件。\n"
        "请完成以下两件事：\n"
        "1. 准确识别并完整抄录截图中的核心题目（忽略手机顶部状态栏、底部导航栏、无关App按钮或装饰）。\n"
        "2. 仔细演算/推理并给出准确答案和清晰解析。\n\n"
        "请严格按照以下三段固定格式直接输出（不要输出多余开场白或结束语）：\n"
        "【题目】\n"
        "完整还原题干、全部选项（如有 A/B/C/D 请逐行写出）及题中关键图表/表格/公式信息，确保脱离原图也能完整复盘。\n\n"
        "【答案】\n"
        "直接给出明确最终答案（如选项字母、最终数值、填空结论；多问分点列出，简明醒目）。\n\n"
        "【解析】\n"
        "给出简明、逻辑严密的推导过程；数学/物理符号请优先使用手机易读的纯文本 Unicode 写法（如 x²、√2、π、≤、≥、≠、→、×、÷、a/b），避免复杂原始 LaTeX 语法；选择题可简述排除项理由。\n\n"
        "如果截图中没有题目、画面全黑（如受保护界面）或模糊无法辨认，请在【题目】中说明画面情况，在【答案】中写“未识别到有效题目”，并在【解析】中说明原因。\n"
        f"{extra_block}\n"
    )

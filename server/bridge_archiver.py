"""Persist solved questions locally and sync them into logai's Bridge cache."""

from __future__ import annotations

import asyncio
import datetime as dt
import os
import re
import uuid
from typing import Any, Dict

import aiohttp

from config import ServerConfig


_CST = dt.timezone(dt.timedelta(hours=8))
_QUESTION_HEADER_RE = re.compile(r"^## 第 (\d+) 题\b", re.MULTILINE)
_FILENAME_BAD_RE = re.compile(r'[\\/:*?"<>|\r\n\t]+')


def _safe_excerpt(text: str, limit: int = 18) -> str:
    cleaned = _FILENAME_BAD_RE.sub("", (text or "").strip()).replace(" ", "")
    return cleaned[:limit] if cleaned else "题目"


def _format_entry(
    *,
    question_no: int,
    timestamp_str: str,
    model: str,
    question: str,
    answer: str,
    explanation: str,
    raw_text: str,
) -> str:
    lines = [
        f"## 第 {question_no} 题 | {timestamp_str} | {model}",
        "",
    ]
    if question or answer or explanation:
        lines.extend(
            [
                "【题目】",
                question or "（未单独提取题干，详见原始回答）",
                "",
                "【答案】",
                answer or "（无）",
                "",
                "【解析】",
                explanation or raw_text,
            ]
        )
    else:
        lines.append(raw_text)

    lines.extend(["", "---", ""])
    return "\n".join(lines)


class BridgeArchiver:
    """Writes durable UTF-8 question archives and pushes them to logai Bridge."""

    def __init__(self, cfg: ServerConfig) -> None:
        self.cfg = cfg
        self._lock = asyncio.Lock()
        os.makedirs(self.cfg.records_dir, exist_ok=True)

    async def archive_question(
        self,
        *,
        group_id: int,
        mode: str,
        model: str,
        question: str,
        answer: str,
        explanation: str,
        raw_text: str,
    ) -> Dict[str, Any]:
        eff_group = group_id if group_id > 0 else self.cfg.default_bridge_group_id
        eff_mode = mode if mode in ("append", "new") else self.cfg.default_bridge_mode
        now = dt.datetime.now(_CST)
        date_tag = now.strftime("%Y%m%d")
        time_tag = now.strftime("%H%M%S")
        ts_display = now.strftime("%Y-%m-%d %H:%M:%S")

        async with self._lock:
            os.makedirs(self.cfg.records_dir, exist_ok=True)

            if eff_mode == "append":
                local_path = os.path.join(
                    self.cfg.records_dir,
                    f"snapquiz_{date_tag}_g{eff_group}.txt",
                )
                prev_text = ""
                if os.path.exists(local_path):
                    with open(local_path, "r", encoding="utf-8", errors="replace") as fr:
                        prev_text = fr.read()

                existing_nums = [int(m.group(1)) for m in _QUESTION_HEADER_RE.finditer(prev_text)]
                question_no = (max(existing_nums) + 1) if existing_nums else 1

                entry = _format_entry(
                    question_no=question_no,
                    timestamp_str=ts_display,
                    model=model,
                    question=question,
                    answer=answer,
                    explanation=explanation,
                    raw_text=raw_text,
                )

                if prev_text.strip():
                    full_content = prev_text.rstrip() + "\n\n" + entry
                else:
                    header = (
                        f"# SnapQuiz 刷题记录（{now.strftime('%Y-%m-%d')}）\n"
                        f"群号: {eff_group} | 模型: {model}\n\n"
                        "---\n\n"
                    )
                    full_content = header + entry

                with open(local_path, "w", encoding="utf-8") as fw:
                    fw.write(full_content)

                bridge_name = f"snapquiz_{date_tag}.txt"
                file_id = f"snapquiz_{date_tag}"
                push_mode = "upsert"
                payload_content = full_content
            else:
                question_no = 1
                uid = uuid.uuid4().hex[:6]
                excerpt = _safe_excerpt(question or answer)
                local_path = os.path.join(
                    self.cfg.records_dir,
                    f"snapquiz_{date_tag}_{time_tag}_{uid}.txt",
                )
                entry = _format_entry(
                    question_no=1,
                    timestamp_str=ts_display,
                    model=model,
                    question=question,
                    answer=answer,
                    explanation=explanation,
                    raw_text=raw_text,
                )
                with open(local_path, "w", encoding="utf-8") as fw:
                    fw.write(entry)

                bridge_name = f"snapquiz_{time_tag}_{excerpt}.txt"
                file_id = f"snapquiz_{date_tag}_{time_tag}_{uid}"
                push_mode = "new"
                payload_content = entry

        # Push to local logai Bridge API
        url = f"{self.cfg.logai_base_url}/api/bridge_push_text"
        headers: Dict[str, str] = {"Content-Type": "application/json"}
        if self.cfg.logai_bridge_token:
            headers["Authorization"] = self.cfg.logai_bridge_token

        req_body = {
            "group_id": eff_group,
            "name": bridge_name,
            "content": payload_content,
            "mode": push_mode,
            "file_id": file_id,
        }

        try:
            timeout = aiohttp.ClientTimeout(total=10)
            async with aiohttp.ClientSession(timeout=timeout) as session:
                async with session.post(url, json=req_body, headers=headers) as resp:
                    data = await resp.json(content_type=None)
                    if resp.status != 200 or data.get("status") != "ok":
                        return {
                            "ok": False,
                            "error": f"logai bridge 返回异常 (HTTP {resp.status}): {data}",
                            "local_path": local_path,
                            "group_id": eff_group,
                            "mode": eff_mode,
                            "question_no": question_no,
                        }
                    return {
                        "ok": True,
                        "group_id": eff_group,
                        "mode": eff_mode,
                        "question_no": question_no,
                        "ref": data.get("ref", ""),
                        "short_ref": data.get("short_ref", ""),
                        "name": data.get("name", bridge_name),
                        "content_key": data.get("content_key", ""),
                        "content_url": data.get("content_url", ""),
                        "file_path": data.get("file_path", ""),
                        "local_path": local_path,
                        "text_chars": data.get("text_chars", len(payload_content)),
                    }
        except Exception as exc:
            return {
                "ok": False,
                "error": f"连接 logai bridge 失败: {exc}",
                "local_path": local_path,
                "group_id": eff_group,
                "mode": eff_mode,
                "question_no": question_no,
            }

"""Measure a DeepSeek extraction and semantic-grouping baseline on synthetic messages."""

from __future__ import annotations

import argparse
import json
from concurrent.futures import ThreadPoolExecutor
from itertools import combinations
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "server"))
from orchestra.deepseek import complete_json


SOURCE_TIME = "2026-12-07T08:00:00+08:00"
ROWS = [
    "请提交调研报告，明天18:00前。地点：甲楼，材料：甲附件，提交方式：甲平台。",
    "请提交调研报告，明天18:00前。地点：甲楼，材料：甲附件，提交方式：甲平台。",
    "调研报告截止时间调整为后天20:00。",
    "取消提交调研报告。",
    "请提交调研报告，今天15:00前。地点：乙楼，材料：乙附件，提交方式：乙平台。",
    "请提交选题问卷，明天17:00前。地点：丙楼，材料：丙附件，提交方式：丙平台。",
    "选题调查问卷截止时间调整为后天16:00。",
]
GOLD_GROUPS = ("report-a", "report-a", "report-a", "report-a", "report-b", "survey", "survey")
GOLD_DEADLINES = {2: "2026-12-09T20:00:00+08:00", 6: "2026-12-09T16:00:00+08:00"}
GOLD_FINAL = {
    "report-a": ("CANCELED", "2026-12-09T20:00:00+08:00"),
    "report-b": ("ACTIVE", "2026-12-07T15:00:00+08:00"),
    "survey": ("ACTIVE", "2026-12-09T16:00:00+08:00"),
}
EXTRACT = (
    "对单条合成高校通知独立提取任务。只返回 JSON 字段 title, action, deadline, "
    "location, materials, submission_method。action 用 CREATE、CHANGE、CANCEL 或 UNKNOWN。"
    "deadline 能准确确定时返回 ISO 8601 数值，不能时填 null。只依据该条输入和时间。"
)
GROUP = (
    "对按接收顺序提供的独立任务抽取结果做普通语义去重。只有同一项任务或其补充、修改、取消应进同组。"
    "根据名称、截止及地点等判断同名歧义。只返回 JSON，字段 groups 为数组，"
    "每个元素是同一组消息的整数 id 数组。每条消息恰好出现一次。"
)


def independently_extract(item: tuple[int, str]) -> dict:
    index, message = item
    result = complete_json(EXTRACT, json.dumps({"message": message, "time": SOURCE_TIME}, ensure_ascii=False), max_tokens=450)
    if not isinstance(result, dict):
        raise RuntimeError(f"DeepSeek returned no extraction for row {index}")
    return {**result, "id": index}


def measure(extracted: list[dict], groups: list[list[int]]) -> dict:
    membership: dict[int, int] = {}
    for group_index, group in enumerate(groups):
        for row in group:
            if type(row) is not int or row in membership:
                raise ValueError("Invalid or repeated row ID in model grouping")
            membership[row] = group_index
    if set(membership) != set(range(len(ROWS))):
        raise ValueError("Model grouping does not cover the fixed corpus")
    pairs = list(combinations(range(len(ROWS)), 2))
    labelled = {pair for pair in pairs if GOLD_GROUPS[pair[0]] == GOLD_GROUPS[pair[1]]}
    predicted = {pair for pair in pairs if membership[pair[0]] == membership[pair[1]]}
    true = len(predicted & labelled)
    classified_changes = sum(extracted[i].get("action") == "CHANGE" and extracted[i].get("deadline") == deadline
                             for i, deadline in GOLD_DEADLINES.items())
    final_matches = 0
    wrong_automatic_writes = 0
    expected_sizes = {label: GOLD_GROUPS.count(label) for label in GOLD_FINAL}
    for group in groups:
        members = sorted(group)
        labels = {GOLD_GROUPS[i] for i in members}
        status = "ACTIVE"
        deadline = None
        for index in members:
            item = extracted[index]
            action = item.get("action")
            if action in {"CHANGE", "CANCEL"}:
                earlier_labels = {GOLD_GROUPS[prior] for prior in members if prior < index}
                if earlier_labels - {GOLD_GROUPS[index]}:
                    wrong_automatic_writes += 1
            if action == "CANCEL":
                status = "CANCELED"
            elif item.get("deadline") is not None:
                deadline = item["deadline"]
        if len(labels) == 1:
            label = next(iter(labels))
            final_matches += len(members) == expected_sizes[label] and (status, deadline) == GOLD_FINAL[label]
    return {
        "same_task_pairs": {"true_positive": true, "predicted": len(predicted), "gold": len(labelled)},
        "correct_deadline_amendments": {"count": classified_changes, "total": len(GOLD_DEADLINES)},
        "gold_terminal_tasks_matched": {"count": final_matches, "total": len(GOLD_FINAL)},
        "amendments_or_cancellations_with_conflicting_prior_members": wrong_automatic_writes,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    with ThreadPoolExecutor(max_workers=4) as workers:
        extracted = list(workers.map(independently_extract, enumerate(ROWS)))
    grouped = complete_json(GROUP, json.dumps(extracted, ensure_ascii=False), max_tokens=600)
    if not isinstance(grouped, dict) or not isinstance(grouped.get("groups"), list):
        raise RuntimeError("DeepSeek returned no valid grouping")
    report = {"sample": "synthetic", "source_time": SOURCE_TIME, "provider": "DeepSeek", "model": "deepseek-flash",
              "input": ROWS, "extractions": extracted, "groups": grouped["groups"], "metrics": measure(extracted, grouped["groups"])}
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf8")
    print(json.dumps(report["metrics"], ensure_ascii=False))


if __name__ == "__main__":
    main()

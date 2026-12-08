"""Score consented daily-task observations without storing the source text.

Each JSONL object describes a labelled observation for one strategy. Use an
opaque observation ID, a population, and booleans representing actual labels
and readbacks. Missing measurements stay missing instead of becoming zero.
"""

import argparse
from collections import defaultdict
from datetime import datetime
import json
from pathlib import Path
from statistics import median


STRATEGIES = {"manual", "rules_fixed", "model_fixed", "model_personalized"}
POPULATIONS = {"unit_fixture", "synthetic_android", "physical_android", "real_qq", "longitudinal"}


def fraction(parts):
    return {"n": sum(parts), "total": len(parts), "value": sum(parts) / len(parts) if parts else None}


def optional_measurement(rows, field):
    values = [row[field] for row in rows if isinstance(row.get(field), (int, float)) and not isinstance(row[field], bool)]
    return {"n": len(values), "median": median(values) if values else None}


def timestamp(value):
    result = datetime.fromisoformat(value)
    if result.utcoffset() is None:
        raise ValueError("Use timezone-aware reminder timestamps.")
    return result


def evaluate(rows):
    groups = defaultdict(list)
    seen = set()
    for row in rows:
        population, strategy, observation = row["population"], row["strategy"], row["observation_id"]
        key = population, strategy, observation
        if population not in POPULATIONS or strategy not in STRATEGIES or key in seen:
            raise ValueError("Invalid group or duplicate observation in one strategy.")
        if not isinstance(row["expected_task"], bool) or not isinstance(row["proposed_task"], bool):
            raise ValueError("Use adjudicated boolean labels for expected_task and proposed_task.")
        groups[population, strategy].append(row)
        seen.add(key)
    output = {}
    for (population, strategy), samples in groups.items():
        correct = [row for row in samples if row["expected_task"] and row["proposed_task"]]
        predicted = [row for row in samples if row["proposed_task"]]
        expected = [row for row in samples if row["expected_task"]]
        timing = [abs((timestamp(row["system_accepted_at"]) - timestamp(row["scheduled_at"])).total_seconds())
                  for row in samples if row.get("system_accepted_at") and row.get("scheduled_at")]
        measured = lambda key: fraction([row[key] for row in samples if isinstance(row.get(key), bool)])
        results = {
            "precision": fraction([row["expected_task"] for row in predicted]),
            "recall": fraction([row["proposed_task"] for row in expected]),
            "deadline_accuracy": fraction([row["deadline_correct"] for row in correct if isinstance(row.get("deadline_correct"), bool)]),
            "deduplication_accuracy": measured("merge_correct"),
            "reminder_absolute_delay_seconds": {"n": len(timing), "median": median(timing) if timing else None},
            "unnecessary_reminder_rate": measured("user_reported_unnecessary"),
            "route_availability": measured("route_usable"),
            "reported_omission_rate": measured("user_reported_omitted"),
        }
        for field in ("interaction_count", "elapsed_seconds", "cpu_seconds", "peak_memory_mb", "battery_mah", "network_bytes"):
            results[field] = optional_measurement(samples, field)
        output.setdefault(population, {})[strategy] = results
    return output


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("observations", type=Path, help="Consented and adjudicated JSONL")
    options = cli.parse_args()
    with options.observations.open(encoding="utf-8") as source:
        print(json.dumps(evaluate(json.loads(line) for line in source if line.strip()), indent=2))

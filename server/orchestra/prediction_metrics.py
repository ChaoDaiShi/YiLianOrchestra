"""Evaluate locally supplied, labelled action outcomes without inventing probabilities."""

import argparse
from collections import defaultdict
from datetime import datetime
import json
import math


def evaluate(rows, top_k=3, bins=10, *, test_start=None, as_of=None):
    if type(top_k) is not int or type(bins) is not int or top_k < 1 or bins < 1:
        raise ValueError("Top-K and bin count must be positive integers")
    if test_start is None and as_of is None:
        return _ranking_metrics(rows, top_k, bins)
    test_start = _timestamp(test_start, "test_start")
    as_of = _timestamp(as_of, "as_of")
    if test_start > as_of:
        raise ValueError("The test start must be at or before the label cutoff")
    return _evaluate_temporal(rows, top_k, bins, test_start, as_of)


def _ranking_metrics(rows, top_k, bins):
    total = top_one = top_hits = probability_samples = 0
    squared_error = 0.0
    confidence_bins = [[] for _ in range(bins)]
    for row in rows:
        candidates = row["candidates"]
        observed = row["outcome"]
        if (not isinstance(candidates, list) or not isinstance(observed, str) or not observed
                or any(not isinstance(item, str) or not item for item in candidates)
                or len(set(candidates)) != len(candidates)):
            raise ValueError("Each sample needs ordered distinct candidate IDs and a labelled outcome")
        total += 1
        top_one += int(bool(candidates) and candidates[0] == observed)
        top_hits += int(observed in candidates[:top_k])
        values = row.get("probabilities")
        if values is None:
            continue
        if (not isinstance(values, dict) or observed not in values or not set(candidates) <= values.keys()
                or any(not isinstance(key, str) or not key for key in values)
                or any(type(value) not in (int, float) or not math.isfinite(value) or not 0 <= value <= 1
                       for value in values.values())
                or not math.isclose(sum(values.values()), 1, abs_tol=1e-6)):
            raise ValueError("Probability rows must declare a complete, normalized action space")
        probability_samples += 1
        squared_error += sum((value - int(action == observed)) ** 2 for action, value in values.items())
        predicted = max(sorted(values), key=values.__getitem__)
        confidence = values[predicted]
        confidence_bins[min(bins - 1, int(confidence * bins))].append((confidence, int(predicted == observed)))
    calibration = sum(abs(sum(confidence - correct for confidence, correct in bucket))
                      for bucket in confidence_bins)
    return {
        "samples": total,
        "probability_samples": probability_samples,
        "top_1_accuracy": top_one / total if total else None,
        "top_k": top_k,
        "top_k_accuracy": top_hits / total if total else None,
        "brier_score": squared_error / probability_samples if probability_samples else None,
        "ece": calibration / probability_samples if probability_samples else None,
        "ece_bins": bins,
    }


def _timestamp(value, field):
    try:
        instant = datetime.fromisoformat(value)
    except (TypeError, ValueError):
        raise ValueError(f"{field} must be an ISO 8601 timestamp with UTC offset") from None
    if instant.utcoffset() is None:
        raise ValueError(f"{field} must be an ISO 8601 timestamp with UTC offset")
    return instant


def _optional_timestamp(value, field):
    return _timestamp(value, field) if value is not None else None


def _verify_snapshot(row, generated_at, test_start):
    for field in ("user_id", "scenario", "model_version"):
        if not isinstance(row.get(field), str) or not row[field].strip():
            raise ValueError(f"Each decision snapshot must declare {field}")
    if type(row.get("predicted_positive")) is not bool:
        raise ValueError("Each decision snapshot must declare a boolean predicted_positive")
    if "trained_through" not in row or "evidence_observed_through" not in row:
        raise ValueError("Each decision snapshot must declare training and evidence cutoffs or null")
    trained_through = _optional_timestamp(row["trained_through"], "trained_through")
    if trained_through is not None and trained_through >= test_start:
        raise ValueError("All training labels must have been available before the test start")
    evidence_through = _optional_timestamp(row["evidence_observed_through"], "evidence_observed_through")
    if evidence_through is not None and evidence_through > generated_at:
        raise ValueError("Decision evidence was unavailable at the time of prediction")


def _observed_decision(row, generated_at, as_of):
    window_start = _timestamp(row.get("window_start"), "window_start")
    window_end = _timestamp(row.get("window_end"), "window_end")
    if window_start < generated_at or window_end <= window_start:
        raise ValueError("A decision requires a nonempty prospective outcome window")
    actual = row.get("actual_positive")
    labelled_at = _optional_timestamp(row.get("label_observed_at"), "label_observed_at")
    if actual is None or labelled_at is None or labelled_at > as_of:
        return None, None
    if type(actual) is not bool:
        raise ValueError("actual_positive must be a boolean or null")
    actual_at = _optional_timestamp(row.get("actual_at"), "actual_at")
    if actual:
        if actual_at is None or not window_start <= actual_at < window_end or actual_at <= generated_at:
            return None, None
        if labelled_at < actual_at:
            return None, None
    elif labelled_at < window_end:
        return None, None
    invalidated = _optional_timestamp(row.get("invalidated_at"), "invalidated_at")
    if invalidated is not None and (invalidated < window_end if not actual else invalidated <= actual_at):
        return None, None
    lead = (actual_at - generated_at).total_seconds() / 60 if actual else None
    return actual, lead


def _evaluate_temporal(rows, top_k, bins, test_start, as_of, *, alerts_only=False):
    decisions = []
    by_user = defaultdict(list)
    by_scenario = defaultdict(list)
    by_user_and_scenario = defaultdict(lambda: defaultdict(list))
    outside = 0
    for row in rows:
        generated_at = _timestamp(row.get("generated_at"), "generated_at")
        if not test_start <= generated_at <= as_of:
            outside += 1
            continue
        _verify_snapshot(row, generated_at, test_start)
        actual, lead = _observed_decision(row, generated_at, as_of)
        decision = (row, actual, lead)
        user, scenario = row["user_id"], row["scenario"]
        decisions.append(decision)
        by_user[user].append(decision)
        by_scenario[scenario].append(decision)
        by_user_and_scenario[user][scenario].append(decision)
    def summarize(group):
        return _decision_metrics(group, top_k, bins, alerts_only=alerts_only)

    return summarize(decisions) | {
        "test_start": test_start.isoformat(),
        "as_of": as_of.isoformat(),
        "outside_test_period": outside,
        "by_user": {key: summarize(rows) for key, rows in sorted(by_user.items())},
        "by_scenario": {key: summarize(rows) for key, rows in sorted(by_scenario.items())},
        "by_user_and_scenario": {
            user: {key: summarize(rows) for key, rows in sorted(scenarios.items())}
            for user, scenarios in sorted(by_user_and_scenario.items())
        },
    }


def _decision_metrics(decisions, top_k, bins, *, alerts_only):
    counts = {"tp": 0, "fp": 0, "tn": 0, "fn": 0}
    kinds = {(True, True): "tp", (True, False): "fp", (False, False): "tn", (False, True): "fn"}
    leads = []
    ranked = []
    for row, actual, lead in decisions:
        if actual is None:
            continue
        kind = kinds[row["predicted_positive"], actual]
        counts[kind] += 1
        if kind == "tp":
            leads.append(lead)
        if row.get("outcome") is not None:
            ranked.append(row)
    tp, fp, tn, fn = (counts[key] for key in ("tp", "fp", "tn", "fn"))
    known = tp + fp + tn + fn
    return _ranking_metrics(ranked, top_k, bins) | {
        "status": "evaluated" if known else "unavailable",
        "decision_snapshots": len(decisions),
        "labelled_decisions": known,
        "unavailable_labels": len(decisions) - known,
        "confusion_matrix": counts | {"tn": None, "fn": None} if alerts_only else counts,
        "precision": tp / (tp + fp) if tp + fp else None,
        "recall": tp / (tp + fn) if tp + fn and not alerts_only else None,
        "false_positive_rate": fp / (fp + tn) if fp + tn and not alerts_only else None,
        "false_negative_rate": fn / (fn + tp) if fn + tp and not alerts_only else None,
        "lead_samples": len(leads),
        "mean_lead_minutes": sum(leads) / len(leads) if leads else None,
    }


def evaluate_android_export(snapshot, *, user_id, test_start, as_of, labels=()):
    """Score only verifiable alerted forecasts in a private Android export."""
    test_start = _timestamp(test_start, "test_start")
    as_of = _timestamp(as_of, "as_of")
    if not test_start <= as_of <= _timestamp(snapshot.get("exported_at"), "exported_at"):
        raise ValueError("The Android label cutoff must be between the test start and the local export time")
    events = {event["event_id"]: event for event in snapshot.get("events", [])}
    invalidated = {record["prediction_id"]: record["at"] for record in snapshot.get("prediction_lifecycle", [])
                   if record["stage"] == "invalidated"}
    labelled = {}
    for label in labels:
        prediction_id = label["prediction_id"]
        if prediction_id in labelled:
            raise ValueError("Use one actual label per prediction ID")
        labelled[prediction_id] = label
    rows = []
    forecasts = snapshot.get("predictions", [])
    for forecast in forecasts:
        kind = forecast["kind"]
        classification = forecast.get("classification")
        if classification != "conditional_forecast" and not (classification is None and kind == "environment_condition"):
            continue
        generated = _timestamp(forecast["evaluated_at"], "evaluated_at")
        window_start = _timestamp(forecast["window_start"], "window_start")
        window_end = _timestamp(forecast["window_end"], "window_end")
        if window_start < generated or window_end <= window_start:
            continue
        evidence_ids = forecast["evidence_ids"]
        if not evidence_ids or any(event_id not in events for event_id in evidence_ids):
            continue
        evidence_through = max(_timestamp(events[event_id]["observed_at"], "observed_at") for event_id in evidence_ids)
        if evidence_through > generated:
            continue
        forecast_id = forecast["id"]
        outcome = labelled.get(forecast_id, forecast.get("outcome") or {})
        rows.append({
            "user_id": user_id,
            "scenario": kind + ":" + "+".join(sorted(forecast["domains"])),
            "model_version": forecast["model_version"],
            "generated_at": generated.isoformat(),
            "trained_through": None,
            "evidence_observed_through": evidence_through.isoformat(),
            "window_start": window_start.isoformat(),
            "window_end": window_end.isoformat(),
            "predicted_positive": True,
            "invalidated_at": invalidated.get(forecast_id),
            "actual_positive": outcome.get("actual_positive"),
            "actual_at": outcome.get("actual_at"),
            "label_observed_at": outcome.get("label_observed_at"),
        })
    return _evaluate_temporal(rows, 3, 10, test_start, as_of, alerts_only=True) | {
        "coverage": "alerts_only",
        "excluded_android_predictions": len(forecasts) - len(rows),
    }


def _jsonl(stream):
    return (json.loads(line) for line in stream if line.strip())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path", help="Path to local JSON Lines with consented, labelled outcomes")
    parser.add_argument("--top-k", type=int, default=3)
    parser.add_argument("--bins", type=int, default=10)
    parser.add_argument("--test-start", help="Earliest held-out decision time (ISO 8601 with UTC offset)")
    parser.add_argument("--as-of", help="Cutoff for decisions and available labels (ISO 8601 with UTC offset)")
    parser.add_argument("--android-export", action="store_true", help="Read a private Android life-twin.json export")
    parser.add_argument("--user-id", help="Pseudonym for an Android export")
    parser.add_argument("--labels", help="Local JSON Lines containing opt-in actual risk labels for an Android export")
    args = parser.parse_args()
    if args.android_export:
        if not args.user_id or not args.test_start or not args.as_of:
            parser.error("--android-export requires --user-id, --test-start and --as-of")
        labels = []
        if args.labels:
            with open(args.labels, encoding="utf-8") as stream:
                labels = list(_jsonl(stream))
        with open(args.path, encoding="utf-8") as stream:
            result = evaluate_android_export(json.load(stream), user_id=args.user_id, labels=labels,
                                             test_start=args.test_start, as_of=args.as_of)
    else:
        with open(args.path, encoding="utf-8") as stream:
            result = evaluate(_jsonl(stream), args.top_k, args.bins, test_start=args.test_start, as_of=args.as_of)
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()

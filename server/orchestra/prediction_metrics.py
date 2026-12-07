"""Evaluate locally supplied, labelled action outcomes without inventing probabilities."""

import argparse
import json
import math


def evaluate(rows, top_k=3, bins=10):
    if type(top_k) is not int or type(bins) is not int or top_k < 1 or bins < 1:
        raise ValueError("Top-K and bin count must be positive integers")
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path", help="Path to local JSON Lines with consented, labelled outcomes")
    parser.add_argument("--top-k", type=int, default=3)
    parser.add_argument("--bins", type=int, default=10)
    args = parser.parse_args()
    with open(args.path, encoding="utf-8") as stream:
        result = evaluate((json.loads(line) for line in stream if line.strip()), args.top_k, args.bins)
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()

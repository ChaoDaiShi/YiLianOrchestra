import pytest

from orchestra.prediction_metrics import evaluate, evaluate_android_export


def test_labelled_top_k_without_probabilities_reports_only_observed_accuracy():
    result = evaluate([
        {"candidates": ["look_up", "compare"], "outcome": "compare"},
        {"candidates": ["remind"], "outcome": "remind"},
    ], top_k=2, bins=5)
    assert result["samples"] == 2
    assert result["top_1_accuracy"] == 0.5
    assert result["top_k_accuracy"] == 1
    assert result["brier_score"] is None and result["ece"] is None


def test_labelled_probability_metrics_use_the_complete_declared_sample_space():
    result = evaluate([
        {"candidates": ["a", "b"], "outcome": "a", "probabilities": {"a": 0.8, "b": 0.2}},
        {"candidates": ["a", "b"], "outcome": "b", "probabilities": {"a": 0.8, "b": 0.2}},
    ], top_k=2, bins=5)
    assert result["probability_samples"] == 2
    assert result["brier_score"] == pytest.approx(0.68)
    assert result["ece"] == pytest.approx(0.3)
    with pytest.raises(ValueError):
        evaluate([{"candidates": ["a"], "outcome": "b", "probabilities": {"a": 1}}])


def decision(**changes):
    return {
        "user_id": "p01",
        "scenario": "commute",
        "model_version": "v1.1",
        "generated_at": "2027-01-03T09:00:00+08:00",
        "trained_through": "2027-01-02T00:00:00Z",
        "evidence_observed_through": "2027-01-03T00:59:00Z",
        "window_start": "2027-01-03T01:15:00Z",
        "window_end": "2027-01-03T02:00:00Z",
        "candidates": ["remind", "none"],
        "predicted_positive": True,
        "outcome": "remind",
        "actual_positive": True,
        "actual_at": "2027-01-03T01:20:00Z",
        "label_observed_at": "2027-01-03T04:00:00Z",
    } | changes


def temporal(rows, as_of="2027-01-04T00:00:00Z"):
    return evaluate(rows, test_start="2027-01-03T00:00:00Z", as_of=as_of)


def test_temporal_metrics_include_missed_alerts_and_separate_user_and_scenario_groups():
    negative = {"actual_positive": False, "actual_at": None, "outcome": "none"}
    result = temporal([
        decision(),
        decision(user_id="p02", candidates=[], predicted_positive=False),
        decision(scenario="budget", **negative),
        decision(user_id="p02", scenario="budget", candidates=[], predicted_positive=False, **negative),
    ])
    assert result["samples"] == result["labelled_decisions"] == 4
    assert result["confusion_matrix"] == {"tp": 1, "fp": 1, "tn": 1, "fn": 1}
    assert result["precision"] == result["recall"] == 0.5
    assert result["false_positive_rate"] == result["false_negative_rate"] == 0.5
    assert result["top_k_accuracy"] == 0.5
    assert result["mean_lead_minutes"] == 20.0 and result["lead_samples"] == 1
    assert result["brier_score"] is result["ece"] is None
    assert result["by_user"]["p02"]["confusion_matrix"]["fn"] == 1
    assert result["by_scenario"]["commute"]["recall"] == 0.5
    assert result["by_user_and_scenario"]["p02"]["budget"]["false_positive_rate"] == 0


def test_temporal_cutoff_excludes_training_rows_and_unavailable_labels_without_imputing_negatives():
    result = temporal([
        decision(generated_at="2027-01-02T23:59:59Z"),
        decision(generated_at="2027-01-04T00:00:01Z"),
        decision(actual_positive=None, actual_at=None, outcome=None, label_observed_at=None),
        decision(invalidated_at="2027-01-03T01:17:00Z"),
        decision(actual_positive=False, actual_at=None, label_observed_at="2027-01-03T01:30:00Z"),
        decision(label_observed_at="2027-01-04T00:00:01Z"),
    ])
    assert result["outside_test_period"] == 2
    assert result["unavailable_labels"] == 4
    assert result["status"] == "unavailable"
    assert result["samples"] == result["labelled_decisions"] == 0
    assert result["precision"] is result["top_k_accuracy"] is None
    assert result["by_user"]["p01"]["status"] == "unavailable"


@pytest.mark.parametrize(("changes", "error"), [
    ({"evidence_observed_through": "2027-01-03T01:00:01Z"}, "evidence"),
    ({"trained_through": "2027-01-03T00:00:00Z"}, "training"),
    ({"generated_at": "2027-01-03T01:00:00"}, "UTC offset"),
])
def test_temporal_evaluation_rejects_leaking_or_ambiguous_snapshots(changes, error):
    with pytest.raises(ValueError, match=error):
        temporal([decision(**changes)])


def test_out_of_window_or_already_occurred_outcomes_cannot_be_counted_as_predictions():
    result = temporal([
        decision(actual_at="2027-01-03T02:00:00Z"),
        decision(window_start="2027-01-03T01:00:00Z", actual_at="2027-01-03T01:00:00Z"),
        decision(actual_at="2027-01-03T01:14:59Z"),
    ])
    assert result["status"] == "unavailable"
    assert result["unavailable_labels"] == 3
    assert result["mean_lead_minutes"] is None


def test_temporal_binary_and_ranking_metrics_use_their_own_label_availability():
    result = temporal([
        decision(outcome=None),
        decision(actual_positive=None, actual_at=None, outcome="none"),
    ])
    assert result["samples"] == 0
    assert result["labelled_decisions"] == 1
    assert result["precision"] == 1.0
    assert result["top_1_accuracy"] is None


def test_android_export_only_scores_verified_prospective_risk_labels():
    forecast = {
        "id": "f1", "kind": "goal_conflict", "classification": "conditional_forecast", "domains": ["D07", "D02"],
        "evaluated_at": "2027-01-03T01:00:00Z", "window_start": "2027-01-03T01:15:00Z",
        "window_end": "2027-01-03T02:00:00Z", "model_version": "robust-v1.1",
        "options": [{"id": "move"}], "evidence_ids": ["private-event1"],
        "outcome": {"label": "本人确认达成", "at": "2027-01-03T03:00:00Z"},
    }
    export = {
        "exported_at": "2027-01-04T00:00:00Z",
        "events": [{"event_id": "private-event1", "observed_at": "2027-01-03T00:59:00Z"}],
        "predictions": [forecast, forecast | {"id": "f2"},
                        forecast | {"id": "f3", "classification": "routine_deviation"},
                        forecast | {"id": "f4", "evidence_ids": ["missing-event"]},
                        forecast | {"id": "f5", "window_end": "2027-01-03T01:00:00Z"}],
    }
    labels = [{"prediction_id": "f1", "actual_positive": True, "actual_at": "2027-01-03T01:20:00Z",
               "label_observed_at": "2027-01-03T03:00:00Z"}]
    result = evaluate_android_export(export, user_id="p01", labels=labels,
                                     test_start="2027-01-03T00:00:00Z", as_of="2027-01-04T00:00:00Z")
    assert result["coverage"] == "alerts_only"
    assert result["decision_snapshots"] == 2
    assert result["unavailable_labels"] == 1
    assert result["excluded_android_predictions"] == 3
    assert result["precision"] == 1 and result["mean_lead_minutes"] == 20
    assert result["confusion_matrix"] == {"tp": 1, "fp": 0, "tn": None, "fn": None}
    assert result["recall"] is result["false_positive_rate"] is result["false_negative_rate"] is None
    assert result["top_k_accuracy"] is None
    assert result["by_scenario"]["goal_conflict:D02+D07"]["recall"] is None

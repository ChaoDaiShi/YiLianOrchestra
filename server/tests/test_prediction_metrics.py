import pytest

from orchestra.prediction_metrics import evaluate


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

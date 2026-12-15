"""Unit tests for the routing-eval analysis (no models or network)."""

import sys
from decimal import Decimal
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from analyze import evaluate, recommend, report, tier_for  # noqa: E402


def result(pid, complexity, small_ok, medium_ok, route_up=False, costs=("0.001", "0.01", "0.1")):
    tiers = {}
    for tier, ok, cost in zip(("small", "medium", "large"), (small_ok, medium_ok, True), costs):
        tiers[tier] = {"cost_usd": cost}
        if tier != "large":
            tiers[tier]["judge"] = {"acceptable": ok, "reason": "ok" if ok else "missed rubric"}
    return {"id": pid, "category": "c", "difficulty": "easy", "complexity": complexity,
            "route_up": route_up, "tiers": tiers}


def test_tier_for_mirrors_the_gateway_router():
    assert tier_for(0.10, False, 0.35, 0.60) == "small"
    assert tier_for(0.35, False, 0.35, 0.60) == "medium"
    assert tier_for(0.60, False, 0.35, 0.60) == "large"
    assert tier_for(0.10, True, 0.35, 0.60) == "medium"
    assert tier_for(0.90, True, 0.35, 0.60) == "large"


def test_evaluate_counts_quality_and_cost_for_simulated_thresholds():
    results = [result("a", 0.1, True, True), result("b", 0.4, False, True), result("c", 0.8, False, False)]
    outcome = evaluate(results, 0.35, 0.60)
    assert outcome.tier_counts == {"small": 1, "medium": 1, "large": 1}
    assert outcome.retention == 1.0
    assert outcome.cost_usd == Decimal("0.111")
    assert outcome.baseline_usd == Decimal("0.3")
    # Routing b to small would send it to a tier that fell short.
    assert evaluate(results, 0.5, 0.6).retention < 1.0


def test_failed_answers_count_against_quality():
    broken = result("a", 0.1, True, True)
    broken["tiers"]["small"]["error"] = "HTTP 500"
    assert evaluate([broken], 0.35, 0.60).retention == 0.0


def test_recommend_finds_the_cheapest_thresholds_meeting_the_target():
    results = [result(str(i), c, ok_small, ok_medium) for i, (c, ok_small, ok_medium) in enumerate([
        (0.05, True, True), (0.20, True, True), (0.30, False, True), (0.50, False, True), (0.70, False, False)])]
    best = recommend(results, target_retention=1.0)
    assert best is not None and best.retention == 1.0
    # The cheapest perfect routing sends 0.05 and 0.20 small, 0.30 and 0.50 medium, 0.70 large.
    assert best.tier_counts == {"small": 2, "medium": 2, "large": 1}
    assert recommend([result("x", 0.1, False, False, costs=(None, None, None))], 0.5) is None


def test_report_lists_current_recommended_and_misses():
    results = [result("easy", 0.1, True, True), result("hard", 0.2, False, False)]
    text, summary = report(results, (0.35, 0.60), 0.95, title="t")
    assert "Current config" in text and "Recommended" in text
    assert "`hard` (complexity 0.20 → small): missed rubric" in text
    assert summary["current"]["quality_retention"] == 0.5
    assert summary["recommended"]["quality_retention"] == 1.0


def test_classifier_separation_reports_ranking_and_threshold_gap():
    from analyze import classifier_separation, separation_markdown

    results = [dict(result(f"e{i}", c, True, True), difficulty="easy") for i, c in enumerate([0.1, 0.2])]
    results += [dict(result(f"h{i}", c, False, False), difficulty="hard") for i, c in enumerate([0.15, 0.3])]
    sep = classifier_separation(results)
    assert sep["ranking"]["hard_over_easy"] == 0.75
    assert sep["by_difficulty"]["hard"]["max"] == 0.3
    assert any("sends all of them to the small tier" in line for line in separation_markdown(results, (0.35, 0.6)))


def test_learned_route_up_is_recomputed_per_threshold():
    from analyze import route_tier

    learned = {"complexity": 0.31, "route_up": True, "route_up_margin": 0.05}
    assert route_tier(learned, 0.35, 0.60) == "medium"   # just below 0.35: bumped
    assert route_tier(learned, 0.30, 0.60) == "medium"   # now above the threshold: no bump needed
    assert route_tier(learned, 0.45, 0.60) == "small"    # far below: recorded flag must not apply
    heuristic = {"complexity": 0.31, "route_up": True}
    assert route_tier(heuristic, 0.45, 0.60) == "medium"  # fixed band: recorded flag kept

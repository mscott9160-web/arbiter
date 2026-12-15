"""Offline analysis of routing-eval results.

Each result holds a prompt's classifier complexity and route_up flag plus the
answer, cost, and judge verdict for every tier. Because all tiers were run,
any pair of routing thresholds can be simulated without calling a model again:
the simulated router picks a tier per prompt, and the answer and cost for that
tier are already known.

A cheaper tier's answer is "acceptable" when the judge rated it at least as good
as the large tier's answer (within a tolerance). The large tier is the quality
reference, so it is always acceptable. Missing or failed answers count as not
acceptable, so errors make the numbers worse, never better.
"""

from __future__ import annotations

import json
from collections import defaultdict
from dataclasses import dataclass
from decimal import Decimal
from pathlib import Path
from typing import Any, Iterable

TIERS = ("small", "medium", "large")


def tier_for(complexity: float, route_up: bool, medium_threshold: float, large_threshold: float) -> str:
    """Mirror of the gateway's ModelRouter.tierFor (without min_quality_tier)."""
    index = 2 if complexity >= large_threshold else 1 if complexity >= medium_threshold else 0
    if route_up:
        index = min(index + 1, 2)
    return TIERS[index]


def route_up_for(result: dict[str, Any], medium_threshold: float, large_threshold: float) -> bool:
    """The learned classifier routes up when a score sits just below a threshold, so its
    flag must be recomputed for each candidate pair. Results record that with
    ``route_up_margin``; results without it (the heuristic's fixed band) keep the
    recorded flag."""
    margin = result.get("route_up_margin")
    if margin is None:
        return bool(result.get("route_up", False))
    score = result["complexity"]
    return any(t - margin <= score < t for t in (medium_threshold, large_threshold))


def route_tier(result: dict[str, Any], medium_threshold: float, large_threshold: float) -> str:
    return tier_for(result["complexity"], route_up_for(result, medium_threshold, large_threshold),
                    medium_threshold, large_threshold)


def acceptable(result: dict[str, Any], tier: str) -> bool:
    answer = result["tiers"].get(tier) or {}
    if answer.get("error"):
        return False
    if tier == "large":
        return True
    judge = answer.get("judge") or {}
    return bool(judge.get("acceptable"))


def cost(result: dict[str, Any], tier: str) -> Decimal | None:
    value = (result["tiers"].get(tier) or {}).get("cost_usd")
    return None if value is None else Decimal(str(value))


@dataclass(frozen=True)
class Outcome:
    medium_threshold: float
    large_threshold: float
    prompts: int
    retention: float
    cost_usd: Decimal
    baseline_usd: Decimal
    unpriced: int
    tier_counts: dict[str, int]

    @property
    def savings_pct(self) -> float | None:
        if self.baseline_usd <= 0:
            return None
        return float((self.baseline_usd - self.cost_usd) / self.baseline_usd * 100)

    def as_dict(self) -> dict[str, Any]:
        return {
            "medium_threshold": self.medium_threshold,
            "large_threshold": self.large_threshold,
            "prompts": self.prompts,
            "quality_retention": round(self.retention, 4),
            "cost_usd": str(self.cost_usd),
            "baseline_usd": str(self.baseline_usd),
            "savings_pct": None if self.savings_pct is None else round(self.savings_pct, 2),
            "unpriced_prompts": self.unpriced,
            "tier_counts": self.tier_counts,
        }


def evaluate(results: list[dict[str, Any]], medium_threshold: float, large_threshold: float) -> Outcome:
    """Quality retention and cost if the router used these thresholds.

    Cost and baseline are summed only over prompts where both the chosen tier and
    the large tier are priced, so savings compare like with like.
    """
    good = 0
    total_cost = Decimal(0)
    baseline = Decimal(0)
    unpriced = 0
    counts = {tier: 0 for tier in TIERS}
    for result in results:
        tier = route_tier(result, medium_threshold, large_threshold)
        counts[tier] += 1
        if acceptable(result, tier):
            good += 1
        chosen, reference = cost(result, tier), cost(result, "large")
        if chosen is None or reference is None:
            unpriced += 1
            continue
        total_cost += chosen
        baseline += reference
    retention = good / len(results) if results else 0.0
    return Outcome(medium_threshold, large_threshold, len(results), retention, total_cost, baseline, unpriced, counts)


def sweep(results: list[dict[str, Any]], step: float = 0.05) -> list[Outcome]:
    points = [round(i * step, 4) for i in range(int(round(1 / step)) + 1)]
    return [evaluate(results, m, l) for m in points for l in points if m <= l]


def recommend(results: list[dict[str, Any]], target_retention: float, step: float = 0.05) -> Outcome | None:
    """Cheapest thresholds that keep quality retention at or above the target.

    Ties break toward higher retention, then toward higher thresholds (more
    traffic on cheaper tiers is the point, so prefer the least conservative).
    """
    candidates = [o for o in sweep(results, step) if o.retention >= target_retention and o.unpriced == 0]
    if not candidates:
        return None
    return min(candidates, key=lambda o: (o.cost_usd, -o.retention, -o.medium_threshold, -o.large_threshold))


def by_category(results: list[dict[str, Any]], medium_threshold: float, large_threshold: float) -> dict[str, Outcome]:
    groups: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for result in results:
        groups[result["category"]].append(result)
    return {name: evaluate(items, medium_threshold, large_threshold) for name, items in sorted(groups.items())}


def tier_quality(results: list[dict[str, Any]]) -> dict[str, dict[str, Any]]:
    """How often each cheaper tier matched the large tier, by difficulty label."""
    table: dict[str, dict[str, Any]] = {}
    for tier in ("small", "medium"):
        rows: dict[str, list[bool]] = defaultdict(list)
        for result in results:
            rows[result.get("difficulty", "unlabeled")].append(acceptable(result, tier))
        table[tier] = {label: round(sum(v) / len(v), 3) for label, v in sorted(rows.items())}
    return table


def classifier_separation(results: list[dict[str, Any]]) -> dict[str, Any]:
    """How well complexity scores order the difficulty labels (model-free).

    ``ranking`` is the probability that a random prompt from the harder label
    scores above one from the easier label (0.5 is a coin flip, 1.0 is perfect).
    """
    groups: dict[str, list[float]] = defaultdict(list)
    for result in results:
        groups[result.get("difficulty", "unlabeled")].append(float(result["complexity"]))
    stats = {label: {"prompts": len(v), "mean": round(sum(v) / len(v), 3), "min": round(min(v), 3),
                     "max": round(max(v), 3)} for label, v in groups.items() if v}

    def ranking(harder: str, easier: str) -> float | None:
        a, b = groups.get(harder), groups.get(easier)
        if not a or not b:
            return None
        wins = sum(1.0 if x > y else 0.5 if x == y else 0.0 for x in a for y in b)
        return round(wins / (len(a) * len(b)), 3)

    return {"by_difficulty": stats, "ranking": {
        "hard_over_easy": ranking("hard", "easy"),
        "medium_over_easy": ranking("medium", "easy"),
        "hard_over_medium": ranking("hard", "medium"),
    }}


def separation_markdown(results: list[dict[str, Any]], current: tuple[float, float]) -> list[str]:
    sep = classifier_separation(results)
    lines = ["## Classifier separation (model-free)", "",
             "| Difficulty label | Prompts | Mean complexity | Min | Max |", "| --- | --- | --- | --- | --- |"]
    for label in ("easy", "medium", "hard"):
        if label in sep["by_difficulty"]:
            row = sep["by_difficulty"][label]
            lines.append(f"| {label} | {row['prompts']} | {row['mean']:.2f} | {row['min']:.2f} | {row['max']:.2f} |")
    rank = sep["ranking"]
    lines += ["", "Chance a harder prompt scores above an easier one (0.50 is a coin flip, 1.00 is perfect): "
              f"hard over easy {rank['hard_over_easy']}, medium over easy {rank['medium_over_easy']}, "
              f"hard over medium {rank['hard_over_medium']}."]
    hard = sep["by_difficulty"].get("hard")
    if hard and hard["max"] < current[0]:
        lines += ["", f"Every hard prompt scores below the medium threshold ({current[0]:.2f}), "
                  "so the current config sends all of them to the small tier."]
    lines.append("")
    return lines


def load(path: Path) -> list[dict[str, Any]]:
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def _pct(value: float | None) -> str:
    return "n/a" if value is None else f"{value:.1f}%"


def report(
    results: list[dict[str, Any]],
    current: tuple[float, float],
    target_retention: float,
    *,
    title: str,
    notes: Iterable[str] = (),
) -> tuple[str, dict[str, Any]]:
    now = evaluate(results, *current)
    best = recommend(results, target_retention)
    always_large = evaluate(results, 0.0, 0.0) if results else None
    lines = [f"# {title}", ""]
    lines += [f"> {note}" for note in notes]
    if notes:
        lines.append("")
    lines += [
        f"{len(results)} prompts. A cheaper tier's answer counts as acceptable when the judge rated it at "
        "least as good as the large tier's answer. Costs use verified rates for the exact model that answered.",
        "",
        "| Routing | Medium ≥ | Large ≥ | Quality retention | Cost | Savings vs. all-large | small / medium / large |",
        "| --- | --- | --- | --- | --- | --- | --- |",
    ]

    def row(name: str, outcome: Outcome) -> str:
        counts = outcome.tier_counts
        return (
            f"| {name} | {outcome.medium_threshold:.2f} | {outcome.large_threshold:.2f} | "
            f"{outcome.retention * 100:.1f}% | ${outcome.cost_usd:.4f} | {_pct(outcome.savings_pct)} | "
            f"{counts['small']} / {counts['medium']} / {counts['large']} |"
        )

    lines.append(row("Current config", now))
    if best is not None:
        lines.append(row(f"Recommended (≥{target_retention * 100:.0f}% retention)", best))
    if always_large is not None:
        lines.append(row("Always large (baseline)", always_large))
    lines.append("")
    if best is None:
        lines += [
            f"No threshold pair reaches {target_retention * 100:.0f}% retention with every prompt priced. "
            "Lower the target, add verified prices, or improve the cheaper tiers.",
            "",
        ]
    if now.unpriced:
        lines += [f"{now.unpriced} prompt(s) lacked a verified price for the chosen or baseline model; "
                  "they are excluded from cost and savings.", ""]

    lines += ["## By category (current config)", "", "| Category | Prompts | Retention | Savings |", "| --- | --- | --- | --- |"]
    for name, outcome in by_category(results, *current).items():
        lines.append(f"| {name} | {outcome.prompts} | {outcome.retention * 100:.0f}% | {_pct(outcome.savings_pct)} |")
    lines.append("")

    lines += separation_markdown(results, current)

    quality = tier_quality(results)
    labels = sorted({label for table in quality.values() for label in table})
    lines += ["## Cheaper tiers vs. large, by difficulty label", "",
              "| Tier | " + " | ".join(labels) + " |", "| --- |" + " --- |" * len(labels)]
    for tier, table in quality.items():
        lines.append(f"| {tier} | " + " | ".join(f"{table.get(label, 0) * 100:.0f}%" for label in labels) + " |")
    lines.append("")

    misses = [r for r in results if not acceptable(r, route_tier(r, *current))]
    if misses:
        lines += ["## Prompts the current config routes to a tier that fell short", ""]
        for result in misses:
            tier = route_tier(result, *current)
            reason = ((result["tiers"].get(tier) or {}).get("judge") or {}).get("reason") \
                or (result["tiers"].get(tier) or {}).get("error") or ""
            lines.append(f"- `{result['id']}` (complexity {result['complexity']:.2f} → {tier}): {reason}")
        lines.append("")

    summary = {
        "prompts": len(results),
        "target_retention": target_retention,
        "current": now.as_dict(),
        "recommended": None if best is None else best.as_dict(),
        "always_large": None if always_large is None else always_large.as_dict(),
        "tier_quality_by_difficulty": quality,
        "classifier_separation": classifier_separation(results),
    }
    return "\n".join(lines), summary

"""Chooses the complexity scorer and decides when to route up.

ARBITER_CLASSIFIER_MODE       learned (default) or heuristic
ARBITER_CLASSIFIER_WEIGHTS    path to weights JSON (default: the bundled model)
ARBITER_ROUTE_UP_THRESHOLDS   comma-separated tier thresholds, default "0.35,0.60";
                              keep these equal to the gateway's routing thresholds
ARBITER_ROUTE_UP_MARGIN       default 0.05; a score this close below a threshold is
                              treated as uncertain and the gateway bumps it one tier
"""
from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

from app.heuristics import CLASSIFIER_VERSION as HEURISTIC_VERSION
from app.heuristics import classify_prompt
from app.learned import DEFAULT_WEIGHTS, LearnedModel


@dataclass(frozen=True)
class Classification:
    complexity: float
    task_class: str
    version: str
    uncertainty_band: bool
    features: dict[str, float]


@dataclass(frozen=True)
class Scorer:
    mode: str
    model: LearnedModel | None
    thresholds: tuple[float, ...]
    margin: float

    @classmethod
    def from_env(cls, env: dict[str, str] | None = None) -> "Scorer":
        env = os.environ if env is None else env
        mode = env.get("ARBITER_CLASSIFIER_MODE", "learned").strip().lower()
        if mode not in ("learned", "heuristic"):
            raise ValueError("ARBITER_CLASSIFIER_MODE must be learned or heuristic")
        thresholds = tuple(sorted(float(x) for x in env.get("ARBITER_ROUTE_UP_THRESHOLDS", "0.35,0.60").split(",")))
        margin = float(env.get("ARBITER_ROUTE_UP_MARGIN", "0.05"))
        if not all(0.0 <= t <= 1.0 for t in thresholds) or not 0.0 <= margin < 0.5:
            raise ValueError("route-up thresholds must be in [0, 1] and the margin in [0, 0.5)")
        model = LearnedModel.load(Path(env.get("ARBITER_CLASSIFIER_WEIGHTS", DEFAULT_WEIGHTS))) if mode == "learned" else None
        return cls(mode=mode, model=model, thresholds=thresholds, margin=margin)

    @property
    def version(self) -> str:
        return self.model.version if self.model else HEURISTIC_VERSION

    def classify(self, prompt: str) -> Classification:
        heuristic = classify_prompt(prompt)  # validates input; task_class and features come from here
        if self.model is None:
            return Classification(heuristic.complexity, heuristic.task_class, HEURISTIC_VERSION,
                                  heuristic.uncertainty_band, heuristic.features)
        complexity = round(self.model.score(prompt), 4)
        uncertain = any(t - self.margin <= complexity < t for t in self.thresholds)
        return Classification(complexity, heuristic.task_class, self.model.version, uncertain, heuristic.features)

"""Learned complexity scorer: a ridge model over word/bigram presence and structural
signals, trained offline (classifier-svc/training/train.py) and loaded from JSON.

No ML runtime: scoring is a sparse dot product in plain Python.
"""
from __future__ import annotations

import json
import math
from dataclasses import dataclass
from pathlib import Path

from app.features import lexical_features, structural_features

DEFAULT_WEIGHTS = Path(__file__).resolve().parent / "model" / "complexity_weights.json"


@dataclass(frozen=True)
class LearnedModel:
    version: str
    intercept: float
    calibration: tuple[float, float]  # (slope, intercept) applied to the raw score
    lexical: dict[str, float]
    structural: dict[str, tuple[float, float, float]]  # name -> (mean, scale, weight)

    @classmethod
    def load(cls, path: Path = DEFAULT_WEIGHTS) -> "LearnedModel":
        data = json.loads(Path(path).read_text(encoding="utf-8"))
        if data.get("format") != 1 or data.get("model") != "ridge":
            raise ValueError(f"unsupported classifier weights in {path}")
        numbers = [data["intercept"], data["calibration"]["slope"], data["calibration"]["intercept"],
                   *data["lexical"].values()]
        numbers += [v[k] for v in data["structural"].values() for k in ("mean", "scale", "weight")]
        if not all(isinstance(n, (int, float)) and math.isfinite(n) for n in numbers):
            raise ValueError(f"classifier weights in {path} contain a non-finite number")
        if any(v["scale"] <= 0 for v in data["structural"].values()):
            raise ValueError(f"classifier weights in {path} have a non-positive feature scale")
        return cls(
            version=data["version"],
            intercept=float(data["intercept"]),
            calibration=(float(data["calibration"]["slope"]), float(data["calibration"]["intercept"])),
            lexical={k: float(v) for k, v in data["lexical"].items()},
            structural={k: (float(v["mean"]), float(v["scale"]), float(v["weight"]))
                        for k, v in data["structural"].items()},
        )

    def score(self, prompt: str) -> float:
        total = self.intercept
        for gram in lexical_features(prompt):
            total += self.lexical.get(gram, 0.0)
        values = structural_features(prompt)
        for name, (mean, scale, weight) in self.structural.items():
            total += weight * (values.get(name, 0.0) - mean) / scale
        raw = min(max(total, 0.0), 1.0)
        return min(max(self.calibration[0] * raw + self.calibration[1], 0.0), 1.0)

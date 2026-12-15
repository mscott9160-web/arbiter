"""Train the learned complexity classifier and export its weights as JSON.

Offline only: needs scikit-learn and numpy (training/requirements.txt). The
service itself loads the exported JSON with plain Python.

    python classifier-svc/training/train.py            # train, cross-validate, write weights
    python classifier-svc/training/train.py --check    # fail if committed weights are stale

The routing eval prompts (eval/routing/prompts.jsonl) are never read here: they
are the held-out test set.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import sys
from collections import Counter
from pathlib import Path

import numpy as np
from sklearn.linear_model import Ridge
from sklearn.model_selection import StratifiedKFold

HERE = Path(__file__).resolve().parent
SERVICE = HERE.parent
sys.path.insert(0, str(SERVICE))
from app.features import lexical_features, structural_features  # noqa: E402

TRAIN_FILE = HERE / "train_prompts.jsonl"
WEIGHTS_FILE = SERVICE / "app" / "model" / "complexity_weights.json"
REPORT_FILE = HERE / "training_report.md"

# Gateway defaults: below 0.35 small, 0.35-0.60 medium, 0.60 and up large.
# Targets sit in the middle of each band so the thresholds mean what they say.
TARGETS = {"easy": 0.10, "medium": 0.475, "hard": 0.85}
THRESHOLDS = (0.35, 0.60)
MIN_DOC_FREQ = 2
ALPHAS = (1.0, 3.0, 10.0, 30.0, 100.0)
SEED = 7


def load(path: Path) -> list[dict]:
    with path.open(encoding="utf-8") as handle:
        return [json.loads(line) for line in handle if line.strip()]


class Featurizer:
    def __init__(self, prompts: list[str]):
        df = Counter(g for p in prompts for g in lexical_features(p))
        self.vocab = sorted(g for g, n in df.items() if n >= MIN_DOC_FREQ)
        self.index = {g: i for i, g in enumerate(self.vocab)}
        rows = [structural_features(p) for p in prompts]
        self.structural = sorted(rows[0])
        matrix = np.array([[r[k] for k in self.structural] for r in rows])
        self.mean = matrix.mean(axis=0)
        self.scale = np.where(matrix.std(axis=0) > 0, matrix.std(axis=0), 1.0)

    def transform(self, prompts: list[str]) -> np.ndarray:
        out = np.zeros((len(prompts), len(self.vocab) + len(self.structural)))
        for row, prompt in enumerate(prompts):
            for gram in lexical_features(prompt):
                if gram in self.index:
                    out[row, self.index[gram]] = 1.0
            values = structural_features(prompt)
            out[row, len(self.vocab):] = (np.array([values[k] for k in self.structural]) - self.mean) / self.scale
        return out


def fit(prompts: list[str], labels: list[str], alpha: float) -> tuple[Featurizer, Ridge]:
    featurizer = Featurizer(prompts)
    model = Ridge(alpha=alpha).fit(featurizer.transform(prompts), [TARGETS[label] for label in labels])
    return featurizer, model


def predict(featurizer: Featurizer, model: Ridge, prompts: list[str]) -> list[float]:
    return [float(min(max(v, 0.0), 1.0)) for v in model.predict(featurizer.transform(prompts))]


def metrics(scores: list[float], labels: list[str]) -> dict:
    """Same ranking definition as eval/routing/analyze.py, plus routing outcomes at the default thresholds."""
    groups: dict[str, list[float]] = {}
    for score, label in zip(scores, labels):
        groups.setdefault(label, []).append(score)

    def ranking(harder: str, easier: str) -> float:
        a, b = groups.get(harder, []), groups.get(easier, [])
        if not a or not b:
            return float("nan")
        return sum(1.0 if x > y else 0.5 if x == y else 0.0 for x in a for y in b) / (len(a) * len(b))

    def tier(score: float) -> str:
        return "large" if score >= THRESHOLDS[1] else "medium" if score >= THRESHOLDS[0] else "small"

    expected = {"easy": "small", "medium": "medium", "hard": "large"}
    routed = [tier(s) for s in scores]
    return {
        "hard_over_easy": ranking("hard", "easy"),
        "medium_over_easy": ranking("medium", "easy"),
        "hard_over_medium": ranking("hard", "medium"),
        "tier_accuracy": sum(r == expected[l] for r, l in zip(routed, labels)) / len(labels),
        "hard_to_small": _rate(routed, labels, "hard", "small"),
        "medium_to_small": _rate(routed, labels, "medium", "small"),
        "easy_to_large": _rate(routed, labels, "easy", "large"),
        "mean_by_label": {k: sum(v) / len(v) for k, v in sorted(groups.items())},
    }


def _rate(routed: list[str], labels: list[str], label: str, tier: str) -> float:
    picked = [r for r, l in zip(routed, labels) if l == label]
    return sum(r == tier for r in picked) / len(picked) if picked else float("nan")


def out_of_fold(prompts: list[str], labels: list[str], alpha: float, folds: int = 5) -> list[float]:
    scores = [0.0] * len(prompts)
    for train_idx, test_idx in StratifiedKFold(folds, shuffle=True, random_state=SEED).split(prompts, labels):
        featurizer, model = fit([prompts[i] for i in train_idx], [labels[i] for i in train_idx], alpha)
        for i, score in zip(test_idx, predict(featurizer, model, [prompts[i] for i in test_idx])):
            scores[i] = score
    return scores


def calibration(scores: list[float], labels: list[str]) -> tuple[float, float]:
    """Linear rescale fitted on out-of-fold scores only. Ridge shrinks predictions toward
    the middle; this stretches them back so the default thresholds keep their meaning."""
    slope, intercept = np.polyfit(np.array(scores), np.array([TARGETS[l] for l in labels]), 1)
    return float(slope), float(intercept)


def apply(scores: list[float], cal: tuple[float, float]) -> list[float]:
    return [min(max(cal[0] * s + cal[1], 0.0), 1.0) for s in scores]


def export(featurizer: Featurizer, model: Ridge, alpha: float, cal: tuple[float, float], digest: str, cv: dict,
           count: int) -> dict:
    n_lex = len(featurizer.vocab)
    lexical = {g: round(float(w), 6) for g, w in zip(featurizer.vocab, model.coef_[:n_lex]) if abs(w) >= 1e-6}
    structural = {name: {"mean": round(float(m), 6), "scale": round(float(s), 6), "weight": round(float(w), 6)}
                  for name, m, s, w in zip(featurizer.structural, featurizer.mean, featurizer.scale,
                                           model.coef_[n_lex:])}
    return {
        "format": 1,
        "model": "ridge",
        "version": "learned-ridge-" + digest[:8],
        "training_set": {"file": "classifier-svc/training/train_prompts.jsonl", "sha256": digest, "prompts": count},
        "alpha": alpha,
        "targets": TARGETS,
        "intercept": round(float(model.intercept_), 6),
        "calibration": {"slope": round(cal[0], 6), "intercept": round(cal[1], 6)},
        "lexical": dict(sorted(lexical.items())),
        "structural": structural,
        "cross_validation": {k: (round(v, 3) if isinstance(v, float) else {kk: round(vv, 3) for kk, vv in v.items()})
                             for k, v in cv.items()},
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--check", action="store_true", help="exit 1 if the committed weights differ from a fresh train")
    args = parser.parse_args()

    rows = load(TRAIN_FILE)
    prompts, labels = [r["prompt"] for r in rows], [r["difficulty"] for r in rows]
    digest = hashlib.sha256(TRAIN_FILE.read_bytes()).hexdigest()

    oof = {alpha: out_of_fold(prompts, labels, alpha) for alpha in ALPHAS}
    cals = {alpha: calibration(oof[alpha], labels) for alpha in ALPHAS}
    results = {alpha: metrics(apply(oof[alpha], cals[alpha]), labels) for alpha in ALPHAS}
    # Pick by what routing cares about most: hard prompts must not land on small, then overall ordering.
    alpha = max(ALPHAS, key=lambda a: (-results[a]["hard_to_small"], results[a]["hard_over_easy"]
                                       + results[a]["medium_over_easy"] + results[a]["hard_over_medium"]))
    featurizer, model = fit(prompts, labels, alpha)
    payload = export(featurizer, model, alpha, cals[alpha], digest, results[alpha], len(rows))
    text = json.dumps(payload, indent=1, sort_keys=False) + "\n"

    if args.check:
        current = WEIGHTS_FILE.read_text(encoding="utf-8") if WEIGHTS_FILE.exists() else ""
        if current != text:
            print("complexity_weights.json is stale: run python classifier-svc/training/train.py", file=sys.stderr)
            return 1
        print("weights are up to date")
        return 0

    WEIGHTS_FILE.parent.mkdir(parents=True, exist_ok=True)
    WEIGHTS_FILE.write_text(text, encoding="utf-8")
    lines = ["# Classifier training report", "",
             f"Training set: {len(rows)} prompts ({dict(Counter(labels))}), sha256 `{digest[:12]}`. "
             "5-fold stratified cross-validation on the training set only; scores are after the linear "
             "calibration fitted on the same out-of-fold predictions (in-sample for the calibration, so "
             "slightly optimistic). The held-out check is eval/routing (see the classifier-only report).", "",
             "| alpha | hard>easy | medium>easy | hard>medium | tier accuracy | hard→small | medium→small | easy→large |",
             "| --- | --- | --- | --- | --- | --- | --- | --- |"]
    for a in ALPHAS:
        m = results[a]
        lines.append(f"| {a}{' (chosen)' if a == alpha else ''} | {m['hard_over_easy']:.3f} | {m['medium_over_easy']:.3f} "
                     f"| {m['hard_over_medium']:.3f} | {m['tier_accuracy']:.2f} | {m['hard_to_small']:.2f} "
                     f"| {m['medium_to_small']:.2f} | {m['easy_to_large']:.2f} |")
    REPORT_FILE.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print("\n".join(lines))
    print(f"\nwrote {WEIGHTS_FILE.relative_to(SERVICE.parent)} ({payload['version']}, "
          f"{len(payload['lexical'])} lexical + {len(payload['structural'])} structural weights)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

import hashlib
import json
import re
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from app.heuristics import CLASSIFIER_VERSION as HEURISTIC_VERSION
from app.learned import DEFAULT_WEIGHTS, LearnedModel
from app.main import app
from app.scoring import Scorer

SERVICE = Path(__file__).resolve().parents[1]
TRAIN = SERVICE / "training" / "train_prompts.jsonl"
EVAL = SERVICE.parent / "eval" / "routing" / "prompts.jsonl"


def _rows(path):
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def test_service_defaults_to_learned_model():
    body = TestClient(app).post("/classify", json={"prompt": "What is 2 + 2?"}).json()
    assert body["classifier_version"] == LearnedModel.load().version
    assert 0.0 <= body["complexity"] <= 1.0


def test_health_reports_classifier_version():
    body = TestClient(app).get("/health").json()
    assert body["classifier_version"].startswith("learned-ridge-")


def test_weights_match_committed_training_set():
    weights = json.loads(DEFAULT_WEIGHTS.read_text(encoding="utf-8"))
    digest = hashlib.sha256(TRAIN.read_bytes()).hexdigest()
    assert weights["training_set"]["sha256"] == digest, "training data changed: run training/train.py"
    assert weights["version"] == "learned-ridge-" + digest[:8]


def test_training_and_eval_sets_do_not_overlap():
    def words(text):
        return set(re.findall(r"[a-z0-9]+", text.lower()))

    train, held_out = _rows(TRAIN), _rows(EVAL)
    assert not {r["prompt"] for r in train} & {r["prompt"] for r in held_out}
    worst = max(len(words(a["prompt"]) & words(b["prompt"])) / len(words(a["prompt"]) | words(b["prompt"]))
                for a in train for b in held_out)
    assert worst < 0.6, f"a training prompt is too close to a held-out eval prompt ({worst:.2f})"


def test_held_out_eval_ordering_does_not_regress():
    """Regression guard on prompts the model never trained on. Not a tuning target."""
    model = LearnedModel.load()
    groups = {}
    for row in _rows(EVAL):
        groups.setdefault(row["difficulty"], []).append(model.score(row["prompt"]))

    def ranking(harder, easier):
        a, b = groups[harder], groups[easier]
        return sum(1.0 if x > y else 0.5 if x == y else 0.0 for x in a for y in b) / (len(a) * len(b))

    assert ranking("hard", "easy") >= 0.90
    assert ranking("medium", "easy") >= 0.80
    assert ranking("hard", "medium") >= 0.75
    assert all(score >= 0.35 for score in groups["hard"]), "a held-out hard prompt would route to small"


def test_harder_prompts_score_higher():
    model = LearnedModel.load()
    easy = model.score("What is the capital of France?")
    hard = model.score("Design a multi-region payment ledger that guarantees exactly-once posting during failover, "
                       "and explain the consistency trade-offs and how you would migrate from a nightly batch.")
    assert easy < 0.35 <= 0.60 <= hard


def test_route_up_fires_just_below_a_threshold():
    scorer = Scorer.from_env({"ARBITER_ROUTE_UP_THRESHOLDS": "0.35,0.60", "ARBITER_ROUTE_UP_MARGIN": "0.05"})
    model = scorer.model

    class Fixed:
        version = model.version

        def __init__(self, value):
            self.value = value

        def score(self, _prompt):
            return self.value

    for value, expected in ((0.29, False), (0.31, True), (0.35, False), (0.56, True), (0.60, False), (0.9, False)):
        fixed = Scorer(mode="learned", model=Fixed(value), thresholds=scorer.thresholds, margin=scorer.margin)
        assert fixed.classify("anything").uncertainty_band is expected, value


def test_heuristic_mode_is_still_available():
    scorer = Scorer.from_env({"ARBITER_CLASSIFIER_MODE": "heuristic"})
    result = scorer.classify("Summarize the key points from this document.")
    assert result.version == HEURISTIC_VERSION
    assert result.task_class == "summarize"


@pytest.mark.parametrize("env", [{"ARBITER_CLASSIFIER_MODE": "onnx"}, {"ARBITER_ROUTE_UP_MARGIN": "0.9"},
                                 {"ARBITER_ROUTE_UP_THRESHOLDS": "0.35,1.5"}])
def test_bad_configuration_fails_fast(env):
    with pytest.raises(ValueError):
        Scorer.from_env(env)


def test_bad_weights_file_is_rejected(tmp_path):
    path = tmp_path / "weights.json"
    path.write_text(json.dumps({"format": 2, "model": "ridge"}), encoding="utf-8")
    with pytest.raises(ValueError):
        Scorer.from_env({"ARBITER_CLASSIFIER_WEIGHTS": str(path)})


@pytest.mark.parametrize("prompt", ["why " * 4_900, "a" + "." * 19_000 + "x", "1) " * 6_500, "o(" * 9_900,
                                    "a" + "." * 500_000 + "x"])
def test_adversarial_prompts_score_quickly(prompt):
    import time

    model = LearnedModel.load()
    start = time.perf_counter()
    model.score(prompt)
    assert time.perf_counter() - start < 0.5


def test_big_o_notation_is_detected():
    from app.features import structural_features

    assert structural_features("Do it in O(n) time.")["complexity_terms"] == 1.0
    assert structural_features("Get and put in O(1)")["complexity_terms"] == 1.0
    assert structural_features("Why does it hang, and how do I fix it?")["explain_why"] == 1.0


def test_zero_threshold_is_allowed():
    scorer = Scorer.from_env({"ARBITER_ROUTE_UP_THRESHOLDS": "0,0.60"})
    assert scorer.thresholds == (0.0, 0.60)


@pytest.mark.parametrize("field", ["scale", "weight"])
def test_weights_with_bad_numbers_are_rejected(tmp_path, field):
    data = json.loads(DEFAULT_WEIGHTS.read_text(encoding="utf-8"))
    name = next(iter(data["structural"]))
    data["structural"][name][field] = 0 if field == "scale" else float("nan")
    path = tmp_path / "weights.json"
    path.write_text(json.dumps(data), encoding="utf-8")
    with pytest.raises(ValueError):
        LearnedModel.load(path)

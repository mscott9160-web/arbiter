"""Measure routing quality and cost against a running Arbiter gateway.

For every prompt in prompts.jsonl the runner asks the gateway for an answer from
each tier (small, medium, large), with caching bypassed. A judge model then
compares each cheaper answer with the large tier's answer against the prompt's
rubric. Answers are priced with the verified rates in config/pricing/pricing.yml
for the exact model that served them. analyze.py then simulates routing
thresholds offline and recommends the cheapest pair that meets the quality target.

    python eval/routing/run_eval.py \\
        --gateway http://localhost:8080 --key "$ARBITER_KEY" \\
        --config arbiter.yml --judge anthropic/claude-opus-5-5

    python eval/routing/run_eval.py --dry-run   # offline pipeline check, synthetic outcomes

Each live run costs real money: 48 prompts x 3 tiers, plus 96 judge calls.
Use --limit to try a few prompts first.
"""

from __future__ import annotations

import argparse
import json
import random
import re
import sys
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from decimal import ROUND_UP, Decimal
from pathlib import Path
from typing import Any

import yaml

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(HERE))
from analyze import TIERS, report  # noqa: E402

JUDGE_PROMPT = """You are grading two answers to the same request. Judge correctness against \
the rubric first, then completeness and following the request's format. Ignore length and style \
unless the request asks for them.

Request:
{prompt}

Rubric (what a good answer must do):
{rubric}

Answer A:
{a}

Answer B:
{b}

Reply with only a JSON object:
{{"score_a": <1-10>, "score_b": <1-10>, "reason": "<one sentence>"}}"""


# ---------------------------------------------------------------------------- config


def load_prompts(path: Path, limit: int | None) -> list[dict[str, Any]]:
    prompts = [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
    return prompts[:limit] if limit else prompts


def load_tiers(path: Path) -> tuple[dict[str, list[str]], tuple[float, float]]:
    config = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
    arbiter = config.get("arbiter", {})
    routing = arbiter.get("routing", {})
    thresholds = (float(routing.get("medium-threshold", 0.35)), float(routing.get("large-threshold", 0.60)))
    tiers = arbiter.get("tiers") or {}
    if not all(tiers.get(tier) for tier in TIERS):
        raise SystemExit(f"{path} must define arbiter.tiers small, medium and large")
    return tiers, thresholds


def load_prices(path: Path) -> dict[str, dict[str, Any]]:
    document = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
    return {rate["target"]: rate for rate in document.get("rates", []) if rate.get("status") == "verified"}


def price(prices: dict[str, dict[str, Any]], target: str, prompt_tokens: int, completion_tokens: int) -> str | None:
    rate = prices.get(target)
    if rate is None:
        return None
    long = rate.get("long_context")
    if long and prompt_tokens > int(long["above_prompt_tokens"]):
        rate = long
    million = Decimal(1_000_000)
    total = (Decimal(rate["input_per_million_usd"]) * prompt_tokens
             + Decimal(rate["output_per_million_usd"]) * completion_tokens) / million
    return str(total.quantize(Decimal("0.0000000001"), rounding=ROUND_UP))


# ---------------------------------------------------------------------------- gateway


class Gateway:
    def __init__(self, url: str, key: str, timeout: float) -> None:
        self.url = url.rstrip("/") + "/v1/chat/completions"
        self.key = key
        self.timeout = timeout
        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def chat(self, model: str, content: str, max_tokens: int) -> tuple[dict[str, Any], dict[str, str], float]:
        body = json.dumps({
            "model": model,
            "messages": [{"role": "user", "content": content}],
            "temperature": 0,
            "max_tokens": max_tokens,
            "x_arbiter": {"cache": "bypass"},
        }).encode()
        request = urllib.request.Request(self.url, data=body, headers={
            "Content-Type": "application/json", "Authorization": f"Bearer {self.key}"})
        last: Exception | None = None
        for attempt in range(4):
            started = time.monotonic()
            try:
                with self.opener.open(request, timeout=self.timeout) as response:
                    payload = json.loads(response.read())
                    headers = {k.lower(): v for k, v in response.headers.items()}
                    return payload, headers, (time.monotonic() - started) * 1000
            except urllib.error.HTTPError as error:
                last = error
                if error.code not in (429, 500, 502, 503, 504):
                    raise RuntimeError(f"HTTP {error.code}: {error.read()[:300]!r}") from error
            except (urllib.error.URLError, TimeoutError) as error:
                last = error
            time.sleep(2 ** attempt)
        raise RuntimeError(f"gateway call failed after retries: {last}")


def served_target(tiers: dict[str, list[str]], tier: str, headers: dict[str, str]) -> str:
    failed = {t for t in headers.get("x-arbiter-fallback-from", "").split(",") if t}
    for target in tiers[tier]:
        if target not in failed:
            return target
    return tiers[tier][-1]


def answer(gateway: Gateway, tiers: dict[str, list[str]], prices: dict[str, dict[str, Any]],
           prompt: dict[str, Any], tier: str, max_tokens: int) -> dict[str, Any]:
    try:
        payload, headers, latency = gateway.chat(tier, prompt["prompt"], max_tokens)
    except RuntimeError as error:
        return {"error": str(error)}
    usage = payload.get("usage") or {}
    target = served_target(tiers, tier, headers)
    prompt_tokens, completion_tokens = int(usage.get("prompt_tokens", 0)), int(usage.get("completion_tokens", 0))
    return {
        "target": target,
        "answer": (payload["choices"][0]["message"].get("content") or ""),
        "prompt_tokens": prompt_tokens,
        "completion_tokens": completion_tokens,
        "cost_usd": price(prices, target, prompt_tokens, completion_tokens),
        "latency_ms": round(latency),
        "complexity": float(headers.get("x-arbiter-complexity", "nan")),
        "route_up": headers.get("x-arbiter-route-up", "false") == "true",
        "task_class": headers.get("x-arbiter-task-class"),
        "classifier_version": headers.get("x-arbiter-classifier-version"),
    }


def parse_verdict(text: str) -> dict[str, Any]:
    match = re.search(r"\{.*\}", text, re.S)
    if not match:
        raise ValueError("judge did not return JSON")
    data = json.loads(match.group(0))
    return {"score_a": int(data["score_a"]), "score_b": int(data["score_b"]), "reason": str(data.get("reason", ""))}


def judge(gateway: Gateway, judge_model: str, prompt: dict[str, Any], candidate: str, reference: str,
          rng: random.Random, tolerance: int) -> dict[str, Any]:
    # Randomize positions so the judge's position bias does not favor either tier.
    candidate_first = rng.random() < 0.5
    a, b = (candidate, reference) if candidate_first else (reference, candidate)
    text = JUDGE_PROMPT.format(prompt=prompt["prompt"], rubric=prompt["rubric"], a=a, b=b)
    last_error = ""
    for _ in range(2):
        try:
            payload, _, _ = gateway.chat(judge_model, text, 300)
            verdict = parse_verdict(payload["choices"][0]["message"].get("content") or "")
            mine, theirs = ((verdict["score_a"], verdict["score_b"]) if candidate_first
                            else (verdict["score_b"], verdict["score_a"]))
            return {"candidate_score": mine, "reference_score": theirs, "reason": verdict["reason"],
                    "acceptable": mine >= theirs - tolerance, "candidate_first": candidate_first}
        except (RuntimeError, ValueError, KeyError) as error:
            last_error = str(error)
    return {"acceptable": False, "reason": f"judge failed: {last_error}"}


def run_live(args: argparse.Namespace) -> tuple[list[dict[str, Any]], tuple[float, float], list[str]]:
    tiers, thresholds = load_tiers(args.config)
    prices = load_prices(args.pricing)
    prompts = load_prompts(args.prompts, args.limit)
    gateway = Gateway(args.gateway, args.key, args.timeout)
    rng = random.Random(args.seed)
    seeds = [rng.random() for _ in prompts]

    def one(index: int) -> dict[str, Any]:
        prompt = prompts[index]
        local = random.Random(seeds[index])
        result = {key: prompt[key] for key in ("id", "category", "difficulty")}
        result["tiers"] = {tier: answer(gateway, tiers, prices, prompt, tier, args.max_tokens) for tier in TIERS}
        large = result["tiers"]["large"]
        reference = next((t for t in TIERS if "complexity" in result["tiers"][t]), None)
        result["complexity"] = result["tiers"][reference]["complexity"] if reference else 1.0
        result["route_up"] = any(result["tiers"][t].get("route_up") for t in TIERS)
        version = next((result["tiers"][t].get("classifier_version") for t in TIERS
                        if result["tiers"][t].get("classifier_version")), "")
        if version.startswith("learned-"):
            result["route_up_margin"] = args.route_up_margin
        for tier in ("small", "medium"):
            entry = result["tiers"][tier]
            if entry.get("error") or large.get("error"):
                entry["judge"] = {"acceptable": False, "reason": entry.get("error") or "large tier failed"}
            else:
                entry["judge"] = judge(gateway, args.judge, prompt, entry["answer"], large["answer"], local,
                                       args.tolerance)
        print(f"  {prompt['id']}: complexity {result['complexity']:.2f}, "
              f"small {'ok' if result['tiers']['small']['judge'].get('acceptable') else 'short'}, "
              f"medium {'ok' if result['tiers']['medium']['judge'].get('acceptable') else 'short'}", flush=True)
        return result

    with ThreadPoolExecutor(max_workers=args.concurrency) as pool:
        results = list(pool.map(one, range(len(prompts))))
    notes = [f"Judge: {args.judge}. Tolerance: a cheaper answer may score up to {args.tolerance} point(s) "
             "below the large answer and still count as acceptable."]
    return results, thresholds, notes


# ---------------------------------------------------------------------------- dry run


def run_dry(args: argparse.Namespace) -> tuple[list[dict[str, Any]], tuple[float, float], list[str]]:
    """Exercise the whole pipeline offline. Complexity comes from the real local
    classifier (--classifier picks learned or heuristic). Answer quality is synthetic
    (small passes easy prompts, medium passes easy and medium), so the numbers say
    nothing about real models."""
    sys.path.insert(0, str(ROOT / "classifier-svc"))
    from app.scoring import Scorer  # type: ignore[import-not-found]

    scorer = Scorer.from_env({"ARBITER_CLASSIFIER_MODE": args.classifier})

    prices = {"demo/small": ("0.10", "0.50"), "demo/medium": ("1.00", "5.00"), "demo/large": ("4.00", "20.00")}
    results = []
    for prompt in load_prompts(args.prompts, args.limit):
        classification = scorer.classify(prompt["prompt"])
        passes = {"small": prompt["difficulty"] == "easy", "medium": prompt["difficulty"] in ("easy", "medium")}
        tiers = {}
        for tier in TIERS:
            input_rate, output_rate = (Decimal(x) for x in prices[f"demo/{tier}"])
            tokens_in, tokens_out = len(prompt["prompt"]) // 4 + 10, 200
            entry = {"target": f"demo/{tier}", "prompt_tokens": tokens_in, "completion_tokens": tokens_out,
                     "cost_usd": str((input_rate * tokens_in + output_rate * tokens_out) / Decimal(1_000_000))}
            if tier != "large":
                entry["judge"] = {"acceptable": passes[tier],
                                  "reason": "synthetic: " + ("passes" if passes[tier] else "falls short")}
            tiers[tier] = entry
        results.append({"id": prompt["id"], "category": prompt["category"], "difficulty": prompt["difficulty"],
                        "complexity": classification.complexity, "route_up": classification.uncertainty_band,
                        **({"route_up_margin": scorer.margin} if scorer.model else {}),
                        "tiers": tiers})
    notes = ["DRY RUN: synthetic answer quality and demo prices. This checks the pipeline only; "
             "it is not a measurement of any model."]
    return results, (0.35, 0.60), notes


# ---------------------------------------------------------------------------- main


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--gateway", default="http://localhost:8080")
    parser.add_argument("--key", help="Arbiter API key (from ARBITER_API_KEYS)")
    parser.add_argument("--config", type=Path, default=ROOT / "arbiter.yml", help="the gateway's arbiter.yml")
    parser.add_argument("--pricing", type=Path, default=ROOT / "config" / "pricing" / "pricing.yml")
    parser.add_argument("--prompts", type=Path, default=HERE / "prompts.jsonl")
    parser.add_argument("--judge", help="pinned provider/model for grading, ideally your strongest model")
    parser.add_argument("--target", type=float, default=0.95, help="quality retention to aim for (0-1)")
    parser.add_argument("--tolerance", type=int, default=1, help="judge points a cheaper answer may trail by")
    parser.add_argument("--limit", type=int, help="only the first N prompts")
    parser.add_argument("--max-tokens", type=int, default=1024)
    parser.add_argument("--concurrency", type=int, default=4)
    parser.add_argument("--timeout", type=float, default=120)
    parser.add_argument("--seed", type=int, default=7)
    parser.add_argument("--out", type=Path, default=HERE / "out")
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--classifier-only", action="store_true",
                        help="score prompts with the local classifier only (no gateway, no cost)")
    parser.add_argument("--classifier", choices=("learned", "heuristic"), default="learned",
                        help="local classifier for --dry-run and --classifier-only (default learned)")
    parser.add_argument("--route-up-margin", type=float, default=0.05,
                        help="the classifier's ARBITER_ROUTE_UP_MARGIN, used to re-evaluate route-up "
                             "for each threshold candidate (default 0.05)")
    args = parser.parse_args()

    if args.classifier_only:
        results, thresholds, _ = run_dry(args)
        from analyze import separation_markdown

        text = "\n".join([f"# Classifier separation ({args.classifier})", ""]
                         + separation_markdown(results, thresholds))
        print(text)
        return 0
    if args.dry_run:
        results, thresholds, notes = run_dry(args)
        title = "Routing evaluation (dry run)"
    else:
        if not args.key or not args.judge:
            parser.error("live runs need --key and --judge (or use --dry-run)")
        print(f"Evaluating {len(load_prompts(args.prompts, args.limit))} prompts against {args.gateway} ...")
        results, thresholds, notes = run_live(args)
        title = "Routing evaluation"

    stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")
    out = args.out / (stamp + ("-dry-run" if args.dry_run else ""))
    out.mkdir(parents=True, exist_ok=True)
    with (out / "results.jsonl").open("w", encoding="utf-8") as handle:
        for result in results:
            handle.write(json.dumps(result) + "\n")
    text, summary = report(results, thresholds, args.target, title=title, notes=notes)
    (out / "report.md").write_text(text + "\n", encoding="utf-8")
    (out / "summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
    print(text)
    print(f"\nWrote {out}/report.md, summary.json and results.jsonl")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

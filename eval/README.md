# Evaluation harness

`cache_poisoning.py` evaluates a held-out set of near-miss prompts against the deterministic demo embedding and generates `bench/cache_precision.json`.

Run:

```powershell
python eval/cache_poisoning.py
```

The artifact is evidence for the demo embedding only. It is not a production quality claim. The shipped semantic threshold must have zero false hits on the held-out near-miss set before this evaluation can pass.


## Routing quality (`eval/routing/`)

Measures whether cheaper tiers answer well enough, what routing saves, and which
thresholds to use.

- `prompts.jsonl`: 48 prompts across 12 task types (factual, rewrite, summarize,
  extract, classify, math, reasoning, code, debug, finance, creative), each with a
  difficulty label and a rubric. Labels are the author's judgment; add your own
  traffic-like prompts for a sharper result.
- `run_eval.py`: asks the gateway for each prompt's answer from **every** tier
  (cache bypassed), has a judge model compare each cheaper answer with the large
  tier's answer against the rubric (answer order randomized to offset position
  bias), and prices each answer at the verified rate of the exact model that
  served it.
- `analyze.py`: because every tier was run, any thresholds can be simulated
  offline. The report shows quality retention and cost for the current config,
  the cheapest thresholds that meet a retention target, per-category results,
  and the prompts the current config routes to a tier that fell short.

```bash
# Free: how well the classifier's scores separate easy, medium and hard prompts
python eval/routing/run_eval.py --classifier-only

# Offline pipeline check (synthetic outcomes; not a measurement)
python eval/routing/run_eval.py --dry-run

# Live: costs real money (48 prompts x 3 tiers + 96 judge calls). Try --limit 5 first.
python eval/routing/run_eval.py --gateway http://localhost:8080 --key "$ARBITER_KEY" \
  --config arbiter.yml --judge anthropic/claude-opus-5-5 --target 0.95
```

Results go to `eval/routing/out/<timestamp>/` (`report.md`, `summary.json`,
`results.jsonl`). Set `arbiter.routing.medium-threshold` and `large-threshold` from
the recommendation, then re-run to confirm.

**Current finding (model-free):** the heuristic classifier barely separates the
labels. Mean complexity is 0.14 (easy), 0.16 (medium) and 0.16 (hard); a hard
prompt outranks an easy one only 66% of the time; and every hard prompt scores
below the 0.35 medium threshold, so the default config sends all of them to the
small tier. Until the classifier improves, the live recommendation is the safe
way to set thresholds.

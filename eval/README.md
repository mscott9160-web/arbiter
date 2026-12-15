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

**Current finding (model-free, held out):** the default classifier is now a small
learned model (`classifier-svc/training/`), trained on a separate 146-prompt set.
These 48 prompts were never used for training. Against the old heuristic:

| Held-out eval set | Heuristic | Learned |
| --- | --- | --- |
| Hard ranked above easy | 0.66 | 0.995 |
| Medium ranked above easy | 0.64 | 0.95 |
| Hard ranked above medium | 0.57 | 0.91 |
| Routed to the labeled tier (default thresholds, with route-up) | 27% | 77% |
| Hard prompts sent to the small tier | 15 of 15 | 0 of 15 |
| Easy prompts sent to the large tier | 0 of 13 | 0 of 13 |

The remaining misses are mostly hard prompts that land in medium. Both prompt sets
were written and labeled by one author, so treat this as evidence that the
classifier ranks difficulty, not as a quality guarantee. The live run is what
measures whether cheaper answers are good enough; set thresholds from its
recommendation. `--classifier heuristic` reproduces the old numbers.

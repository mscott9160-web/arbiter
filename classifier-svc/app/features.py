"""Feature extraction shared by the learned classifier and its training script.

Pure Python on purpose: the service ships no ML runtime. Anything changed here
changes the model's inputs, so retrain (classifier-svc/training/train.py) after
editing and commit the new weights together with this file.
"""
import math
import re

_TOKEN = re.compile(r"[a-z0-9]+(?:[.'][a-z0-9]+)*")

# Signals of how much the prompt demands, independent of its topic.
_STRUCTURAL = {
    # several things asked for at once
    "multi_ask": re.compile(r"\b(?:and (?:explain|show|give|state|list|describe|note|say|recommend|compute|"
                            r"verify|include|flag|identify|mark)|then (?:compute|explain|list|show))\b"),
    "explain_why": re.compile(r"\b(?:explain (?:why|how)|why\b.*\band how|how and why|walk through|justify|"
                              r"justification|prove|proof)\b"),
    "show_work": re.compile(r"\b(?:show (?:the|your) (?:work|calculation|formula|reasoning)|step by step|"
                            r"full (?:strategy|reasoning|sample space))\b"),
    "constraints": re.compile(r"\b(?:without|must|never|guarantee[sd]?|only (?:on|if|when)|at most|at least|"
                              r"under \d|no longer than|while keeping|preserving|handling|handle|constraints?)\b"),
    "tradeoffs": re.compile(r"\b(?:trade-?offs?|compare|versus|vs\.?|pros and cons|recommend|which (?:one|is better)|"
                            r"break even|consistency)\b"),
    "systems": re.compile(r"\b(?:concurren\w*|thread-?safe|deadlock\w*|race|distributed|consensus|idempoten\w*|"
                          r"at-least-once|exactly-once|failover|latency|throughput|per second|scal\w+|"
                          r"multi-tenant|migration|cut ?over|rollouts?|isolation|lock\w*)\b"),
    "complexity_terms": re.compile(r"\b(?:o\(\w+(?: \w+)?\)|time complexity|algorithm|asymptotic)\b"),
    "deliverables": re.compile(r"\b(?:design|architecture|data model|schema|components|plan|strategy|"
                               r"unit tests|failure handling)\b"),
    "uncertainty": re.compile(r"\b(?:cannot be verified|borderline|disagree|conflicting|reconcil\w+|mismatch|"
                              r"ambigu\w+|diagnos\w+|root cause|likely causes?|intermittent\w*)\b"),
    "trivial": re.compile(r"^\s*(?:what is|what does|who|is |which is|how many|name |convert |round |translate |"
                          r"fix the spelling|change this|label |list the|pull out|extract the (?:phone|email|date))"),
    "brevity": re.compile(r"\b(?:one sentence|one-line|one line|in \w+ words|yes or no|only the|single word|"
                          r"five words|in one)\b"),
}
_ENUMERATION = re.compile(r"(?:^|\s)(?:\d+\)|[a-e]\)|[A-E]\))\s")
_NUMBER = re.compile(r"\d[\d,]*(?:\.\d+)?")


def tokens(text: str) -> list[str]:
    return _TOKEN.findall(text.lower())


def lexical_features(text: str) -> set[str]:
    """Word unigrams and bigrams present in the text (binary)."""
    words = tokens(text)
    grams = {"w:" + w for w in words}
    grams.update("b:" + a + "_" + b for a, b in zip(words, words[1:]))
    return grams


def structural_features(text: str) -> dict[str, float]:
    lowered = text.lower()
    words = tokens(text)
    sentences = [s for s in re.split(r"[.!?]+(?:\s|$)", text) if s.strip()]
    features = {name: float(len(pattern.findall(lowered))) for name, pattern in _STRUCTURAL.items()}
    features.update({
        "log_words": math.log1p(len(words)),
        "sentences": float(min(len(sentences), 12)),
        "questions": float(min(text.count("?"), 6)),
        "enumerated_items": float(min(len(_ENUMERATION.findall(text)), 10)),
        "numbers": float(min(len(_NUMBER.findall(text)), 20)),
        "commas": float(min(text.count(","), 20)),
    })
    return features

"""M6.1 bounded soak planning and numeric resource summaries (offline-testable)."""
import math
import random
import statistics

ORDERS = ("JR", "RJ")
POSITIVE = ("normal", "crowded", "composite")
NEGATIVE = {"fast_transition": "transition", "noad": "no_ad"}
NAMES = {"J": "B-m51-java.apk", "R": "C-m51-rust.apk"}
ROUTES = {"J": "java", "R": "rust"}

def scenario_plan(round_no, cycles):
    """Same per-cycle ordering for both backends; last screen is benign no-ad."""
    if not 1 <= cycles <= 20:
        raise ValueError("cycles outside 1..20")
    plan = []
    for cycle in range(cycles):
        choices = list(POSITIVE) + ["fast_transition"]
        random.Random(20261231 + round_no * 100 + cycle).shuffle(choices)
        if cycle == 0:
            choices.remove("normal")
            choices.insert(0, "normal")
        plan.extend(choices + ["noad"])
    return plan

def outcome_error(trial):
    """Require observed outcome and actual expected backend marker separately."""
    scenario = trial["scenario"]
    intended, wrong = trial.get("intended"), trial.get("wrong")
    if wrong != 0:
        return "wrong click or missing outcome"
    marks = trial.get("metrics", {}).get("actions", [])
    if scenario in POSITIVE:
        if trial.get("cause") != "skip" or intended != 1:
            return "positive missed or duplicate"
        if len(marks) != 1 or marks[0]["route"] != ROUTES[trial["backend"]]:
            return "missing/duplicate action marker or unintended fallback"
    elif scenario in NEGATIVE:
        if trial.get("cause") != NEGATIVE[scenario] or intended != 0 or marks:
            return "unexpected action on negative control"
    else:
        return "unknown scenario"
    return None

def distribution(values):
    data = sorted(values)
    if not data:
        return {"n": 0, "p50": None, "p95": None, "max": None}
    return {"n": len(data), "p50": statistics.median(data),
            "p95": data[math.ceil(.95 * len(data)) - 1], "max": data[-1]}

def interval(start, end):
    """Only compare samples from the same process with valid monotonic counters."""
    elapsed = end["elapsed_s"] - start["elapsed_s"]
    ticks = (end["ticks"] - start["ticks"]
             if start["ticks"] is not None and end["ticks"] is not None else None)
    valid = start["pid_stable"] and end["pid_stable"] and elapsed > 0
    valid = valid and ticks is not None and ticks >= 0
    return {"elapsed_s": round(elapsed, 3), "ticks": ticks if valid else None,
            "ticks_per_s": round(ticks / elapsed, 3) if valid else None}

def summarize_soak(runs, blocks):
    result = {}
    for name in NAMES:
        group = [r for r in runs if r["backend"] == name]
        bs = [b for b in blocks if b["backend"] == name]
        positive = [r for r in group if r["scenario"] in POSITIVE]
        scans = [s for r in group for s in r.get("metrics", {}).get("scans", [])]
        samples = [s for b in bs for s in b.get("samples", [])]
        phases = {}
        for phase in ("active", "idle"):
            intervals = [b[phase] for b in bs if phase in b]
            usable = [i for i in intervals if i["ticks"] is not None]
            seconds = sum(i["elapsed_s"] for i in usable)
            ticks = sum(i["ticks"] for i in usable)
            phases[phase] = {"intervals": len(usable), "seconds": round(seconds, 3),
                             "ticks": ticks, "ticks_per_s": round(ticks / seconds, 3) if seconds else None}
        result[name] = {
            "trials": len(group), "positives": len(positive),
            "passed": sum(outcome_error(r) is None for r in group),
            "wrong": sum(r.get("wrong") or 0 for r in group),
            "latency_ms": distribution([r["elapsed_ms"] for r in positive if r["cause"] == "skip"]),
            "scan_us": distribution([s["us"] for s in scans]),
            "pss_kib": distribution([s["pss_kib"] for s in samples if s["pss_kib"] is not None]),
            "scans": len(scans), "nodes": sum(s["nodes"] for s in scans),
            "batches": sum(s["batches"] for s in scans),
            "child_reads": sum(s["child_reads"] for s in scans if s.get("child_reads") is not None),
            "fallback_markers": sum(a["route"] == "fallback" for r in group for a in r.get("metrics", {}).get("actions", [])),
            "blocks": len(bs), "stable_blocks": sum(b.get("process_stable", False) for b in bs),
            "phases": phases,
            "idle_scans": sum(b.get("idle_scans", 0) for b in bs),
            "per_scenario": {sc: distribution([r["elapsed_ms"] for r in positive if r["scenario"] == sc and r["cause"] == "skip"]) for sc in POSITIVE}
        }
    return result

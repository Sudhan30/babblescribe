"""Summarise a results file: pass rate per slice, failures per check, speed, unchanged rate and edit distance."""

from __future__ import annotations

import argparse
import json
from collections import Counter, defaultdict
from pathlib import Path
from statistics import mean, median
from typing import Any

from .checks import CHECK_NAMES


def load(path: Path) -> tuple[dict[str, Any], list[dict[str, Any]]]:
    rows = [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
    meta: dict[str, Any] = next((r for r in rows if r.get("type") == "run"), {})
    return meta, [r for r in rows if r.get("type") == "result"]


def summarise(rows: list[dict[str, Any]]) -> dict[str, Any]:
    by_slice: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for row in rows:
        by_slice[row["slice"]].append(row)
    slices: dict[str, Any] = {}
    for name, items in by_slice.items():
        passed = sum(1 for r in items if r["evaluation"]["passed"] and not r["error"])
        fails: Counter[str] = Counter()
        for r in items:
            for check, result in r["evaluation"]["checks"].items():
                if not result["ok"]:
                    fails[check] += 1
        resolved = [
            r["evaluation"]["corrections_resolved"]
            for r in items
            if r["evaluation"]["corrections_resolved"] is not None
        ]
        slices[name] = {
            "runs": len(items),
            "passed": passed,
            "failed_checks": {c: fails[c] for c in CHECK_NAMES if fails[c]},
            "mean_edit_ratio": round(mean(r["evaluation"]["edit_ratio"] for r in items), 3),
            "unchanged": sum(1 for r in items if r["evaluation"]["unchanged"]),
            "corrections_resolved": f"{sum(resolved)} of {len(resolved)}" if resolved else "n/a",
            "mean_latency_s": round(mean(r["latency_s"] for r in items), 2),
        }
    speeds = [r["tokens_per_second"] for r in rows if r["tokens_per_second"] > 0]
    clean = by_slice.get("clean", [])
    return {
        "runs": len(rows),
        "passed": sum(1 for r in rows if r["evaluation"]["passed"] and not r["error"]),
        "errors": sum(1 for r in rows if r["error"]),
        "unchanged_rate_on_clean": (
            round(sum(1 for r in clean if r["evaluation"]["unchanged"]) / len(clean), 3) if clean else None
        ),
        "mean_latency_s": round(mean(r["latency_s"] for r in rows), 2) if rows else 0.0,
        "mean_tokens_per_second": round(mean(speeds), 1) if speeds else 0.0,
        "mean_output_tokens": round(mean(r["output_tokens"] for r in rows), 1) if rows else 0.0,
        "slices": slices,
    }


def render(meta: dict[str, Any], summary: dict[str, Any]) -> str:
    lines = [
        f"model {meta.get('model', '?')}  prompt {meta.get('prompt', '?')}  litert-lm {meta.get('litert_lm', '?')}",
        f"prompt sha256 {meta.get('prompt_sha256', '?')}",
        f"runs {summary['runs']}  passed {summary['passed']}  errors {summary['errors']}",
        f"unchanged rate on clean passages {summary['unchanged_rate_on_clean']}",
        f"mean latency {summary['mean_latency_s']} s  mean speed {summary['mean_tokens_per_second']} tokens/s  "
        f"mean output {summary['mean_output_tokens']} tokens",
        "",
        "| slice | runs | passed | unchanged | corrections resolved | edit ratio | seconds | failed checks |",
        "|---|---|---|---|---|---|---|---|",
    ]
    for name, s in summary["slices"].items():
        failed = ", ".join(f"{k} {v}" for k, v in s["failed_checks"].items()) or "none"
        lines.append(
            f"| {name} | {s['runs']} | {s['passed']} | {s['unchanged']} | {s['corrections_resolved']} | "
            f"{s['mean_edit_ratio']} | {s['mean_latency_s']} | {failed} |"
        )
    return "\n".join(lines)


SLICE_ORDER = ("english", "spanish", "tamil", "hindi", "arabic", "tamil_english", "clean")


def comparison_table(files: list[Path]) -> str:
    """One markdown table, one row per results file, for comparing models side by side."""
    head = (
        "| model | prompt | passed | " + " | ".join(SLICE_ORDER) + " | clean unchanged | corrections resolved | "
        "median edit ratio | median s | tokens/s | errors |"
    )
    lines = [head, "|" + "---|" * (head.count("|") - 1)]
    for path in files:
        meta, rows = load(path)
        if not rows:
            continue
        summary = summarise(rows)
        per = summary["slices"]
        resolved = [
            r["evaluation"]["corrections_resolved"] for r in rows if r["evaluation"]["corrections_resolved"] is not None
        ]
        clean = per.get("clean")
        speeds = [r["tokens_per_second"] for r in rows if r["tokens_per_second"] > 0]
        cells = [
            str(meta.get("model", path.stem)),
            str(meta.get("prompt", "?")),
            f"{summary['passed']}/{summary['runs']}",
            *[f"{per[n]['passed']}/{per[n]['runs']}" if n in per else "n/a" for n in SLICE_ORDER],
            f"{clean['unchanged']}/{clean['runs']}" if clean else "n/a",
            f"{sum(resolved)}/{len(resolved)}" if resolved else "n/a",
            f"{median(r['evaluation']['edit_ratio'] for r in rows):.2f}",
            f"{median(r['latency_s'] for r in rows):.1f}",
            f"{median(speeds):.1f}" if speeds else "n/a",
            str(summary["errors"]),
        ]
        lines.append("| " + " | ".join(cells) + " |")
    return "\n".join(lines)


def custom_table(files: list[Path]) -> str:
    """Custom runs: passed per instruction and slice, failed checks, median seconds. Edit ratio does not apply."""
    lines = [
        "| model | instruction | passed | english | spanish | median s | failed checks |",
        "|---|---|---|---|---|---|---|",
    ]
    for path in files:
        meta, rows = load(path)
        by_ins: dict[str, list[dict[str, Any]]] = defaultdict(list)
        for r in rows:
            by_ins[r.get("instruction") or "?"].append(r)
        for ins, items in by_ins.items():
            ok = [r for r in items if r["evaluation"]["passed"] and not r["error"]]
            fails: Counter[str] = Counter()
            for r in items:
                for check, result in r["evaluation"]["checks"].items():
                    if not result["ok"]:
                        fails[check] += 1
            per = {
                n: (sum(1 for r in ok if r["slice"] == n), sum(1 for r in items if r["slice"] == n))
                for n in ("english", "spanish")
            }
            failed = ", ".join(f"{k} {v}" for k, v in fails.items()) or "none"
            lines.append(
                f"| {meta.get('model', path.stem)} | {ins} | {len(ok)}/{len(items)} | {per['english'][0]}/{per['english'][1]} | "
                f"{per['spanish'][0]}/{per['spanish'][1]} | {median(r['latency_s'] for r in items):.1f} | {failed} |"
            )
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results", type=Path, nargs="+")
    parser.add_argument("--json", action="store_true", help="print the summary as JSON")
    parser.add_argument("--custom", action="store_true", help="print the Custom run table")
    parser.add_argument("--table", action="store_true", help="print one comparison table for all files")
    args = parser.parse_args(argv)
    if args.custom:
        print(custom_table(args.results))
        return 0
    if args.table:
        print(comparison_table(args.results))
        return 0
    for path in args.results:
        meta, rows = load(path)
        summary = summarise(rows)
        print(json.dumps(summary, ensure_ascii=False, indent=2) if args.json else render(meta, summary))
        print()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

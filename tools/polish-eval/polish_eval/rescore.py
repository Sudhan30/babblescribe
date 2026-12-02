"""Score the stored outputs of results files again with the current checks (after a check was improved).

    uv run python -m polish_eval.rescore results/*.jsonl

Only the `evaluation` of each row changes. Outputs, latency and tokens are kept.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path

from . import checks
from .run import DEFAULT_PASSAGES, load_passages


def rescore(path: Path, passages_path: Path = DEFAULT_PASSAGES) -> int:
    by_id = {p["id"]: p for p in load_passages(passages_path)}
    out: list[str] = []
    changed = 0
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        row = json.loads(line)
        if row.get("type") == "result":
            passage = by_id[row["id"].split(":")[0]]
            only = checks.CUSTOM_REQUIRED if row.get("instruction") else None
            new = checks.evaluate(passage, row["output"], only).to_dict()
            if new != row["evaluation"]:
                changed += 1
            row["evaluation"] = new
        out.append(json.dumps(row, ensure_ascii=False))
    path.write_text("\n".join(out) + "\n", encoding="utf-8")
    return changed


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("results", type=Path, nargs="+")
    args = parser.parse_args(argv)
    for path in args.results:
        print(f"{path.name}: {rescore(path)} rows changed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

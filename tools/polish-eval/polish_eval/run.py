"""Run a `.litertlm` model over the passages on this machine's CPU and score every output.

    uv run --extra run python -m polish_eval.run --model models/Qwen3-0.6B.litertlm --prompt phone

Greedy decoding (top_k 1, temperature 0), thinking off, one fresh conversation per passage, the app's input JSON,
and the app's output budget of `2 * chars + 64` tokens. Raw output is stored next to the cleaned output.
"""

from __future__ import annotations

import argparse
import json
import platform
import re
import sys
import time
from importlib import metadata
from pathlib import Path
from typing import Any

from . import checks, prompts

HERE = Path(__file__).resolve().parent.parent
DEFAULT_PASSAGES = HERE / "data" / "passages.jsonl"
WARMUP_USER = '{"target":"Hello","before_context":"","after_context":"","language":"en","dictionary":[]}'
THINK_BLOCK = re.compile(r"(?s)<think>.*?</think>")


def load_passages(path: Path) -> list[dict[str, Any]]:
    rows = [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
    return rows


def user_message(passage: dict[str, Any]) -> str:
    """The same JSON the app sends: target, empty contexts, the language code and an empty dictionary."""
    return json.dumps(
        {
            "target": passage["input"],
            "before_context": "",
            "after_context": "",
            "language": passage["language"],
            "dictionary": [],
        },
        ensure_ascii=False,
        separators=(",", ":"),
    )


def max_output_tokens(chars: int) -> int:
    """`LocalPolishPlan.maxOutputTokens`: two tokens per character plus 64."""
    return max(chars, 0) * 2 + 64


def sanitize(raw: str) -> str:
    """The part of `PostProcessor.sanitizeResponse` that matters here: trim and drop a thinking block."""
    return THINK_BLOCK.sub("", raw.strip()).strip()


def reply_text(response: Any) -> str:
    """Join the text parts of a LiteRT LM reply."""
    content = response.get("content", []) if isinstance(response, dict) else []
    return "".join(part.get("text", "") for part in content if isinstance(part, dict) and part.get("type") == "text")


def litert_version() -> str:
    try:
        return metadata.version("litert-lm")
    except metadata.PackageNotFoundError:
        return "not installed"


def run(args: argparse.Namespace) -> int:
    import litert_lm  # imported late so checks and tests work without the runtime

    passages = load_passages(Path(args.passages))
    if args.slice:
        passages = [p for p in passages if p["slice"] in args.slice]
    custom = args.prompt == "custom_phone"
    # A job is one passage under one system prompt. Custom runs make one job per passage and instruction.
    jobs: list[tuple[dict[str, Any], prompts.Prompt, str | None]] = []
    if custom:
        spec = json.loads((HERE / "data" / "custom_instructions.json").read_text(encoding="utf-8"))
        for ins in spec["instructions"]:
            cp = prompts.custom_phone(ins["id"], ins["text"])
            jobs += [(p, cp, ins["id"]) for p in passages if p["slice"] in spec["applies_to_slices"]]
        prompt = prompts.Prompt("custom_phone", "")
        hashes = {ins["id"]: prompts.custom_phone(ins["id"], ins["text"]).sha256 for ins in spec["instructions"]}
    else:
        prompt = prompts.by_name(args.prompt)
        jobs = [(p, prompt, None) for p in passages]
        hashes = {}
    if args.limit:
        jobs = jobs[: args.limit]
    model_path = Path(args.model).resolve()
    out_path = Path(args.out) if args.out else HERE / "results" / f"{model_path.stem}.{prompt.name}.jsonl"
    out_path.parent.mkdir(parents=True, exist_ok=True)
    cache_dir = HERE / "models" / ".cache"
    cache_dir.mkdir(parents=True, exist_ok=True)

    litert_lm.set_min_log_severity(litert_lm.LogSeverity.ERROR)
    t0 = time.perf_counter()
    engine = litert_lm.Engine(
        str(model_path),
        backend=litert_lm.Backend.CPU(),
        cache_dir=str(cache_dir),
        enable_benchmark=True,
    )
    load_s = time.perf_counter() - t0
    meta = {
        "type": "run",
        "model": model_path.name,
        "model_bytes": model_path.stat().st_size,
        "prompt": prompt.name,
        "prompt_sha256": prompt.sha256 if not custom else hashes,
        "quality_review": "unreviewed" if custom else None,
        "litert_lm": litert_version(),
        "decoding": {"top_k": 1, "temperature": 0.0, "thinking": args.thinking},
        "engine_load_seconds": round(load_s, 2),
        "machine": {"cpu": platform.processor() or platform.machine(), "python": platform.python_version()},
        "passages": len(jobs),
    }
    print(json.dumps(meta, ensure_ascii=False), file=sys.stderr)

    # "off" sends enable_thinking=False. "template" sends nothing, for bundles whose own template already
    # closes the thinking block (sending both gave Qwen3.5 a doubled empty block and a loop).
    thinking = litert_lm.ThinkingConfig(enable_thinking=False) if args.thinking == "off" else None

    def converse(user: str, budget: int, system: str | None = None) -> tuple[str, float, Any]:
        conversation = engine.create_conversation(
            messages=[{"role": "system", "content": system if system is not None else prompt.text}],
            thinking_config=thinking,
            sampler_config=litert_lm.SamplerConfig(top_k=1, temperature=0.0),
            max_output_tokens=budget,
        )
        try:
            start = time.perf_counter()
            response = conversation.send_message(user)
            elapsed = time.perf_counter() - start
            info = conversation.get_benchmark_info()
        finally:
            conversation.close()
        return reply_text(response), elapsed, info

    if args.warmup:
        converse(WARMUP_USER, 64, jobs[0][1].text if jobs else None)

    with out_path.open("w", encoding="utf-8") as sink:
        sink.write(json.dumps(meta, ensure_ascii=False) + "\n")
        for index, (passage, job_prompt, instruction) in enumerate(jobs, 1):
            budget = max_output_tokens(len(passage["input"]))
            error = None
            raw, elapsed, info = "", 0.0, None
            try:
                raw, elapsed, info = converse(user_message(passage), budget, job_prompt.text)
            except Exception as exc:  # a failed run is a result, not a crash
                error = f"{type(exc).__name__}: {exc}"
            output = sanitize(raw)
            ev = checks.evaluate(passage, output, checks.CUSTOM_REQUIRED if custom else None)
            tokens = int(info.last_decode_token_count) if info is not None else 0
            tps = float(info.last_decode_tokens_per_second) if info is not None else 0.0
            row = {
                "type": "result",
                "id": passage["id"] if instruction is None else f"{passage['id']}:{instruction}",
                "instruction": instruction,
                "slice": passage["slice"],
                "input": passage["input"],
                "output_raw": raw,
                "output": output,
                "latency_s": round(elapsed, 3),
                "output_tokens": tokens,
                "tokens_per_second": round(tps, 2),
                "error": error,
                "evaluation": ev.to_dict(),
            }
            sink.write(json.dumps(row, ensure_ascii=False) + "\n")
            sink.flush()
            status = "ok" if ev.passed and not error else "FAIL " + ",".join(ev.failed_names())
            print(
                f"[{index}/{len(jobs)}] {passage['id']} {elapsed:.1f}s {tokens} tok {status}",
                file=sys.stderr,
            )
    print(f"wrote {out_path}", file=sys.stderr)
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--model", required=True, help="path to a .litertlm file")
    parser.add_argument(
        "--prompt", default="phone", choices=["phone", "light", "polished", "polished_phone", "custom_phone"]
    )
    parser.add_argument("--thinking", default="off", choices=["off", "template"], help="how thinking is turned off")
    parser.add_argument("--passages", default=str(DEFAULT_PASSAGES))
    parser.add_argument("--slice", action="append", help="only this slice (repeatable)")
    parser.add_argument("--limit", type=int, default=0, help="only the first N passages")
    parser.add_argument("--out", help="results file (default results/<model>.<prompt>.jsonl)")
    parser.add_argument("--no-warmup", dest="warmup", action="store_false", help="skip the warm up call")
    return run(parser.parse_args(argv))


if __name__ == "__main__":
    raise SystemExit(main())

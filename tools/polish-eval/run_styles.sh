#!/usr/bin/env bash
# Polished (with the phone additions) and Custom runs for the two Gemma 4 models.
set -u
cd "$(dirname "$0")"
for m in gemma-4-E2B-it gemma-4-E4B-it; do
  for style in polished_phone custom_phone; do
    uv run --extra run python -m polish_eval.run --model "models/$m.litertlm" --prompt "$style" \
      --out "results/$m.$style.jsonl" > "results/$m.$style.log" 2>&1 || echo "$m $style failed" >> results/styles.log
    echo "$m $style done" >> results/styles.log
  done
done
echo STYLES_FINISHED >> results/styles.log

#!/usr/bin/env bash
# Fetch, verify and run every model in models.tsv one after another (CPU timing needs an idle machine).
set -u
cd "$(dirname "$0")"
while IFS=$'\t' read -r name repo commit file size digest; do
  [ -n "$name" ] || continue
  if ! uv run python fetch_models.py "$name"; then echo "$name: fetch or verify failed" >> results/run_all.log; continue; fi
  uv run --extra run python -m polish_eval.run --model "models/$file" --prompt phone --out "results/$name.phone.jsonl" \
    > "results/$name.log" 2>&1 || echo "$name: runner exited non zero" >> results/run_all.log
  echo "$name: done" >> results/run_all.log
done < models.tsv
echo ALL_FINISHED >> results/run_all.log

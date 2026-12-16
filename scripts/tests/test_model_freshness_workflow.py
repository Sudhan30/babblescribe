"""Structural checks of .github/workflows/model-freshness.yml. The repository has no workflow linter and the standard library has no YAML reader,
so this reads the file by its indentation. It pins the rules of ADR 0017 section 6: the triggers, the permissions, the SHA pins, no secret.
Run: python3 -I -m unittest discover -s scripts/tests"""
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent.parent
WORKFLOW = ROOT / ".github/workflows/model-freshness.yml"


def code_lines(text):
    """The lines that are not whole line comments. A trailing comment (the version after a SHA pin) stays."""
    return [line for line in text.splitlines() if line.strip() and not line.lstrip().startswith("#")]


def block(lines, key):
    """The lines indented under a top level [key]: line, up to the next top level line."""
    start = next((i for i, line in enumerate(lines) if line == f"{key}:"), None)
    if start is None:
        return ["(missing block, or its value is on the same line)"]
    end = next((i for i in range(start + 1, len(lines)) if not lines[i].startswith(" ")), len(lines))
    return lines[start + 1:end]


def problems(text):
    """Every rule the workflow breaks, as short sentences. Empty for a good file."""
    lines = code_lines(text)
    found = []
    top = [line.split(":")[0] for line in lines if not line.startswith((" ", "-"))]
    if top != ["name", "on", "permissions", "jobs"]:
        found.append(f"top level keys are {top}")
        return found
    triggers = [line.strip().rstrip(":") for line in block(lines, "on") if re.match(r"  \S", line) and not line.startswith("   ")]
    if triggers != ["schedule", "workflow_dispatch"]:
        found.append(f"triggers are {triggers}, not schedule and workflow_dispatch only")
    crons = re.findall(r"^\s*-\s*cron:\s*'([^']*)'\s*$", text, re.M)
    if len(crons) != 1 or not re.fullmatch(r"\d{1,2} \d{1,2} \* \* [0-6]", crons[0]):
        found.append(f"the schedule is not one weekly cron line: {crons}")
    if [line.strip() for line in block(lines, "permissions")] != ["contents: read"]:
        found.append("permissions are not exactly contents: read")
    if sum(line.strip().startswith("permissions:") for line in lines) != 1:
        found.append("permissions are set more than once")
    if [line.strip() for line in lines if "runs-on:" in line] != ["runs-on: ubuntu-latest"]:
        found.append("the job does not run on exactly ubuntu-latest")
    for i, line in enumerate(lines):
        if "uses:" in line:
            if not re.fullmatch(r"\s*-\s*uses:\s*[\w.-]+/[\w./-]+@[0-9a-f]{40}( #.*)?", line):
                found.append(f"an action is not pinned by a 40 character commit: {line.strip()}")
            if "actions/checkout@" in line:
                step = []
                for follow in lines[i + 1:]:
                    if re.match(r"\s*-\s", follow):
                        break
                    step.append(follow.strip())
                if "persist-credentials: false" not in step:
                    found.append("the checkout does not set persist-credentials: false")
    runs = [line.split("run:", 1)[1].strip() for line in lines if re.match(r"\s*-?\s*run:", line)]
    if runs != ["python3 -I scripts/check_model_defaults.py"]:
        found.append(f"the only command is not the check script run as python3 -I: {runs}")
    banned = (r"pull_request", r"\bpush\b", r"secrets\b", r"GITHUB_TOKEN", r"github\.token", r"\$\{\{", r"actions/cache", r"upload-artifact",
              r"self-hosted", r"\binputs:", r"\benv:", r"container:", r"services:", r"\bgh ", r"git (push|commit|add)", r"\bcurl\b", r"\bwget\b")
    for pattern in banned:
        if any(re.search(pattern, line) for line in lines):
            found.append(f"the file uses something it must not: {pattern}")
    return found


GOOD = WORKFLOW.read_text(encoding="utf-8") if WORKFLOW.exists() else ""


class ModelFreshnessWorkflowTest(unittest.TestCase):
    def test_the_real_workflow_breaks_no_rule(self):
        self.assertEqual([], problems(GOOD))

    def test_the_workflow_says_what_it_covers(self):
        self.assertIn("2 of 8 cloud services", GOOD)
        self.assertIn("60 days", GOOD)

    def check_rejects(self, old, new, expected):
        self.assertIn(old, GOOD, "the fixture edit does not apply to the real file")
        self.assertTrue(any(expected in p for p in problems(GOOD.replace(old, new, 1))), f"no problem named {expected!r}")

    def test_a_one_line_trigger_list_is_refused(self):
        self.check_rejects("on:\n  schedule:\n    - cron: '23 7 * * 1'\n  workflow_dispatch:\n", "on: [push]\n", "triggers are")

    def test_an_extra_trigger_is_refused(self):
        self.check_rejects("on:\n", "on:\n  pull_request_target:\n", "triggers are")
        self.check_rejects("on:\n", "on:\n  push:\n", "triggers are")
        self.check_rejects("on:\n", "on:\n  pull_request:\n", "triggers are")

    def test_the_schedule_must_be_one_weekly_line(self):
        self.check_rejects("'23 7 * * 1'", "'23 7 * * *'", "weekly cron")
        self.check_rejects("    - cron: '23 7 * * 1'\n", "    - cron: '23 7 * * 1'\n    - cron: '5 5 * * 2'\n", "weekly cron")

    def test_permissions_must_stay_read_only(self):
        self.check_rejects("  contents: read\n", "  contents: write\n", "permissions are not")
        self.check_rejects("  contents: read\n", "  contents: read\n  pull-requests: write\n", "permissions are not")
        self.check_rejects("    timeout-minutes: 5\n", "    timeout-minutes: 5\n    permissions:\n      contents: write\n", "more than once")

    def test_an_action_must_be_pinned_by_a_full_commit(self):
        self.check_rejects("@3d3c42e5aac5ba805825da76410c181273ba90b1 # v7.0.1", "@v7", "not pinned")
        self.check_rejects("@3d3c42e5aac5ba805825da76410c181273ba90b1", "@3d3c42e", "not pinned")

    def test_the_checkout_must_not_keep_the_token(self):
        self.check_rejects("persist-credentials: false", "persist-credentials: true", "persist-credentials")

    def test_no_secret_cache_artifact_or_expression_is_allowed(self):
        add = "      - run: python3 -I scripts/check_model_defaults.py\n"
        self.check_rejects(add, add + "        env:\n          K: ${{ secrets.KEY }}\n", "must not")
        self.check_rejects(add, add + "      - uses: actions/cache@55cc8345863c7cc4c66a329aec7e433d2d1c52a9\n", "must not")
        self.check_rejects(add, add + "      - uses: actions/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9\n", "must not")
        self.check_rejects(add, add + "      - run: git push origin HEAD\n", "only command")

    def test_the_job_must_run_on_a_github_hosted_runner(self):
        self.check_rejects("runs-on: ubuntu-latest", "runs-on: self-hosted", "ubuntu-latest")

    def test_the_command_must_be_the_check_run_as_python_i(self):
        self.check_rejects("python3 -I scripts/check_model_defaults.py", "python3 scripts/check_model_defaults.py", "only command")


if __name__ == "__main__":
    unittest.main()

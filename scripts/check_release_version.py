#!/usr/bin/env python3
"""Checks to run before a release is built.

Usage: check_release_version.py [--gradle PATH] [--doc PATH] [--release [--tag TAG [--require-tag]] [--clean-tree] [--git-root PATH]
       [--changelog PATH]] [--no-play-table]

Play table check (always, unless --no-play-table): the doc holds a table under the heading "Last Play upload". Each
data row starts with a versionCode. An empty table passes. Play rejects a versionCode it has already seen, and the code
is one sequence for GitHub and Play, so a build at or below the last upload is a mistake.

Release check (--release): CHANGELOG.md has exactly one heading "## <versionName>" (or "## <versionName>: title") with
text under it, and no Unreleased heading sits below a released heading (a second Unreleased heading is an error too).
An Unreleased heading is any "##" line whose first word is "unreleased", whatever its case, spacing, square brackets,
asterisks, underscores, backticks or words after it. With --tag, the tag must equal v<versionName> exactly, and the
Unreleased headings must have no lines: a line left there would ship in the signed APK under no heading and stay out of
the release notes. Without --tag, such lines are only a note, because the tree after a release keeps them for the next one.

Git checks (--tag, read from --git-root, the repository root by default): the previous release tag is the highest
vX.Y.Z tag below the new version. The released part of CHANGELOG.md is frozen: everything from the first heading at
that tag that is not Unreleased to the end of the file must be, byte for byte, the end of the file now, and the lines
above the first heading must read the same. So a line merged under a version that is already out, a new heading placed
between released sections and a removed or retitled section are all errors. What sits in front of that released part
may hold only Unreleased headings (with no lines under them) and the one "## <versionName>" heading: a heading such as
"## Fixes", "## Upcoming", "## **Unreleased**" or "## 1.0.1" there is an error, because its lines would be left out of
the release notes. If the tag v<versionName> already exists it must point at HEAD. If git, the clone's tags, the previous
tag or its CHANGELOG.md are missing, the check fails and says so: a release is always built from a clone with its tags
(git fetch --tags).
Correcting released text on purpose: set ALLOW_RELEASED_CHANGELOG_EDIT to the exact name of the previous release tag
(the one named in the error, for example v0.33.3). Only the frozen compare is skipped. Every changed line is reported as a
warning by its place (section, line numbers) and never by the text that was removed, because that text is what the edit
is meant to take out of the repository: the new text of an added line is shown. The section of the new version must tell readers what was corrected. A value that is not exactly the previous
release tag fails the check. The heading checks, the tag check and the tree check still run. When to use it: docs/RELEASING.md.
--require-tag (needs --tag): the tag v<versionName> must already exist and point at HEAD. The Play bundle uses it, so a bundle
is never built from another commit than the tagged release.
--clean-tree (also needs --release): fail when git status shows an uncommitted or untracked change, or an untracked file that
the repository's own .gitignore files do not ignore (whatever .git/info/exclude says), or an ignored file in a place the build packs
(app/src, for example app/src/main/jniLibs/, and licenses/, LICENSE and NOTICE, which become APK assets), or a file marked
assume-unchanged or skip-worktree: the build would compile it into the signed APK while the tag shows a clean commit. Every
git call ignores the user's git configuration (status.showUntrackedFiles=no and a global excludes file included) and the
GIT_DIR style variables.
scripts/build-release.sh requires RELEASE_TAG for the GitHub APK and the Play bundle and passes it here. Nothing here publishes or tags.
"""
import argparse
import difflib
import importlib.util
import os
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_GRADLE = ROOT / "app/build.gradle.kts"
DEFAULT_DOC = ROOT / "docs/RELEASING.md"
DEFAULT_CHANGELOG = ROOT / "CHANGELOG.md"
HEADING = "last play upload"
LEVEL2 = re.compile(r"^ {0,3}##(?!#)")
UNRELEASED = re.compile(r"^ {0,3}##(?!#)[\s\[(*_`~<>]*unreleased(?![^\W_])", re.IGNORECASE)  # a letter or digit after the word is another word; an underscore is markup
RELEASE_TAG = re.compile(r"^v(\d+)\.(\d+)\.(\d+)$")
VERSION = re.compile(r"^(\d+)\.(\d+)\.(\d+)$")
VERSIONED_HEADING = re.compile(r"^ {0,3}##\s+v?\d+\.\d+\.\d+")
# The one way through the frozen compare: set it to the exact name of the previous release tag (see docs/RELEASING.md).
OVERRIDE_VARIABLE = "ALLOW_RELEASED_CHANGELOG_EDIT"


def gradle_version_code(text):
    found = re.findall(r"^\s*versionCode\s*=\s*(\d+)\s*$", text, re.MULTILINE)
    if len(found) != 1:
        raise SystemExit(f"expected exactly one versionCode in build.gradle.kts, found {len(found)}")
    return int(found[0])


def gradle_version_name(text):
    found = re.findall(r'^\s*versionName\s*=\s*"([^"]+)"\s*$', text, re.MULTILINE)
    if len(found) != 1:
        raise SystemExit(f"expected exactly one versionName in build.gradle.kts, found {len(found)}")
    return found[0]


def _changelog_module():
    """Load scripts/changelog_section.py by path: `python3 -I` puts no script folder on sys.path."""
    spec = importlib.util.spec_from_file_location("changelog_section", ROOT / "scripts" / "changelog_section.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def unreleased_sections(text):
    """Return (line index, count of non blank lines under it) for every Unreleased heading, in any spelling.

    The count runs to the next level 2 heading. cs.HEADING only knows exact version shaped names, so a spelling such as
    '## [Unreleased]', '##  Unreleased' or '## Unreleased changes' is matched here instead of being skipped."""
    lines = text.splitlines()
    found = []
    for index, line in enumerate(lines):
        if not UNRELEASED.match(line):
            continue
        count = 0
        for after in lines[index + 1:]:
            if LEVEL2.match(after):
                break
            if after.strip():
                count += 1
        found.append((index, count))
    return found


def release_problems(version_name, changelog_text, tag=None):
    """Return (errors, notes) for a release of version_name. Both are lists of plain messages."""
    cs = _changelog_module()
    errors, notes = [], []
    if tag is not None and tag != f"v{version_name}":
        errors.append(f"tag {tag} must be v{version_name} (versionName in app/build.gradle.kts is {version_name})")
    try:
        body = cs.find_section(changelog_text, version_name)
    except ValueError as error:
        body = None
        errors.append(str(error))
    else:
        if body is None:
            errors.append(f"CHANGELOG.md has no '## {version_name}' heading. Rename '## Unreleased' to it in the version bump PR.")
        elif not body:
            errors.append(f"CHANGELOG.md has nothing under '## {version_name}'")
    unreleased = unreleased_sections(changelog_text)
    version_at = [index for name, index in cs.headings(changelog_text) if name == version_name]
    if len(unreleased) > 1:
        errors.append("CHANGELOG.md has more than one '## Unreleased' heading")
    if version_at and any(index > version_at[0] for index, _ in unreleased):
        errors.append("CHANGELOG.md has '## Unreleased' below a released heading: lines added there would read as part of that release")
    count = sum(lines for _, lines in unreleased)
    if count and tag is not None:
        errors.append(f"CHANGELOG.md still has {count} line(s) under '## Unreleased'. Move them under '## {version_name}' in the version bump PR: "
                      "they would ship in this build and be missing from the release notes.")
    elif count:
        notes.append(f"note: {count} line(s) are still under '## Unreleased'. If this is a release build, move them under '## {version_name}' first.")
    return errors, notes


# The git checks must not depend on the user's own git setup. A variable that points git at another repository or index,
# or that injects configuration, is dropped for every call, and -c settings (which outrank every config file) pin the few
# settings that could hide a file: status.showUntrackedFiles=no (common on large repositories), a submodule or diff setting
# that ignores submodule changes, a file system monitor that reports a stale state, and the user's global excludes file.
_GIT_REDIRECTS = ("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE", "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES",
                  "GIT_COMMON_DIR", "GIT_NAMESPACE", "GIT_CONFIG_COUNT", "GIT_CONFIG_PARAMETERS")
# core.excludesFile=/dev/null switches off the user's own excludes file (and the default one under the XDG folder), which would hide files.
# The clone's .git/info/exclude cannot be switched off by a setting: tree_problems lists untracked files by the .gitignore files only.
_GIT_PINNED = ("status.showUntrackedFiles=all", "diff.ignoreSubmodules=none", "core.fsmonitor=false", "core.excludesFile=/dev/null")


def _git_env():
    return {name: value for name, value in os.environ.items()
            if name not in _GIT_REDIRECTS and not name.startswith(("GIT_CONFIG_KEY_", "GIT_CONFIG_VALUE_"))}


def _git(root, *args):
    """Run git in root. Return (exit code, stdout), or (None, message) when git cannot be run."""
    pinned = [part for setting in _GIT_PINNED for part in ("-c", setting)]
    try:
        done = subprocess.run(["git", *pinned, "-C", str(root), *args], capture_output=True, text=True, env=_git_env())
    except OSError as error:
        return None, str(error)
    return done.returncode, done.stdout if done.returncode == 0 else done.stderr.strip()


def _version_tuple(text):
    match = VERSION.match(text)
    return tuple(int(part) for part in match.groups()) if match else None


def _short(text, limit=70):
    return text if len(text) <= limit else text[:limit - 3] + "..."


_LABEL = re.compile(r"^ {0,3}##\s+v?\d+\.\d+\.\d+|^ {0,3}##\s+\S+")


def _section_label(heading):
    """Name a section by the start of its heading ('## 0.9.0' for '## 0.9.0: Before'), never by the whole line."""
    found = _LABEL.match(heading)
    return found.group(0).strip() if found else "the lines above the first heading"


def _first_difference(tail, new, previous):
    """Say where `new` stops matching the released part `tail` (a list of lines) that starts at the same heading.

    It names the section and the line number and does not print the text that is released: a released line may hold the
    private detail somebody is trying to remove, and the message would copy it into transcripts and notes."""
    try:
        at = new.index(tail[0])
    except ValueError:
        return f"a released heading ({_section_label(tail[0])}) is gone or changed"
    section = tail[0]
    for i, line in enumerate(tail):
        if LEVEL2.match(line):
            section = line
        j = at + i
        if j >= len(new) or new[j] != line:
            return f"under '{_section_label(section)}', line {j + 1} of CHANGELOG.md no longer matches {previous} (the text is not shown here)"
    return f"{len(new) - at - len(tail)} extra line(s) follow the last released section"


def _changed_lines(old, new):
    """Return one place description per changed line: where it was in `old` ('-') or where it is in `new` ('+').

    old and new are lists of (line number, text). The text of a removed line is never part of the result; the text of an
    added line is, because it is what the file says now."""
    changes = difflib.SequenceMatcher(None, [text for _, text in old], [text for _, text in new], autojunk=False)
    found = []

    def section_of(items, index):
        for _, text in reversed(items[:index + 1]):
            if LEVEL2.match(text):
                return _section_label(text)
        return "the lines above the first heading"

    for tag, i1, i2, j1, j2 in changes.get_opcodes():
        if tag == "equal":
            continue
        for i in range(i1, i2):
            found.append(f"- removed: old line {old[i][0]}, under '{section_of(old, i)}'")
        for j in range(j1, j2):
            found.append(f"+ added: new line {new[j][0]}, under '{section_of(new, j)}': {new[j][1]}")
    return found


def released_part_problems(version_name, new_text, old_text, previous, allow_edit=None, warnings=None):
    """Compare the released part of CHANGELOG.md with the file at the previous release tag: see the module docstring.

    The released part is every line from the first heading that is not Unreleased to the end. It is compared as raw
    lines, so it also covers headings the version heading pattern does not know (the old ones with an em dash after the version),
    blank lines and the final newline.

    allow_edit is the value of ALLOW_RELEASED_CHANGELOG_EDIT. A value that is not exactly `previous` is an error. The right
    value skips only the frozen compare: the place of every changed line goes to `warnings` (a list) instead, without the text
    of a removed line, and the check for a heading in front of the released part still runs."""
    cs = _changelog_module()
    old, new = old_text.split("\n"), new_text.split("\n")
    old_heads = [i for i, line in enumerate(old) if LEVEL2.match(line)]
    start = next((i for i in old_heads if not UNRELEASED.match(old[i])), None)
    if start is None:
        return [f"CHANGELOG.md at {previous} has no released section, so there is nothing to compare with"]
    tail = old[start:]
    errors = []
    new_heads = [i for i, line in enumerate(new) if LEVEL2.match(line)]
    if allow_edit and allow_edit != previous:
        return [f"{OVERRIDE_VARIABLE} is set to {_short(allow_edit)!r}, but the previous release tag is {previous}. Set it to exactly "
                f"{previous} to allow an edit of the released part of CHANGELOG.md, or unset it."]
    if allow_edit:
        # Where the released part starts in the new file: the old first released heading, or else the first version heading.
        begin = next((i for i in new_heads if new[i] == tail[0]), None)
        if begin is None:
            begin = next((i for i in new_heads if VERSIONED_HEADING.match(new[i]) and
                          not (cs.HEADING.match(new[i]) and cs.HEADING.match(new[i]).group(1) == version_name)), None)
        if begin is None:
            return [f"{OVERRIDE_VARIABLE} is set, but CHANGELOG.md has no released section left to compare with {previous}."]
        first = new_heads[0] if new_heads else len(new)
        old_part = [(n + 1, old[n]) for n in range(old_heads[0])] + [(n + 1, old[n]) for n in range(start, len(old))]
        new_part = [(n + 1, new[n]) for n in range(first)] + [(n + 1, new[n]) for n in range(begin, len(new))]
        changed = _changed_lines(old_part, new_part)
        if warnings is not None:
            if changed:
                warnings.append(f"warning: {OVERRIDE_VARIABLE}={previous} skips the frozen compare. The released part of CHANGELOG.md "
                                f"differs from {previous} in {len(changed)} line(s). Places only: the removed text is not printed "
                                f"(git diff {previous} -- CHANGELOG.md shows it):")
                warnings.extend(f"warning:   {line}" for line in changed)
                warnings.append(f"warning: The section for {version_name} must tell readers what was corrected.")
            else:
                warnings.append(f"warning: {OVERRIDE_VARIABLE} is set, but no released line changed since {previous}. Unset it.")
    else:
        if new[:new_heads[0] if new_heads else len(new)] != old[:old_heads[0]]:
            errors.append(f"CHANGELOG.md changed the lines above its first '##' heading (compared with {previous}). "
                          "Put a new line under the new version instead.")
        if len(new) < len(tail) or new[len(new) - len(tail):] != tail:
            errors.append("CHANGELOG.md changed the part that is already released (compared with "
                          f"{previous}): {_first_difference(tail, new, previous)}. Released sections are frozen: "
                          f"put a correction as a line under '## {version_name}' and move this change out of the released part. "
                          f"To remove a private detail or a false claim from a released section, see 'Correcting a released changelog "
                          f"section' in docs/RELEASING.md ({OVERRIDE_VARIABLE}).")
            return errors
        begin = len(new) - len(tail)
    stray = []
    for line in new[new_heads[0]:begin] if new_heads else []:
        if not LEVEL2.match(line) or UNRELEASED.match(line):
            continue
        found = cs.HEADING.match(line)
        if not (found and found.group(1) == version_name):
            stray.append(_short(line.strip()))
    if stray:
        errors.append("CHANGELOG.md has a '##' heading that is neither '## Unreleased' nor '## " + version_name + "': "
                      + ", ".join(repr(name) for name in stray[:5]) + (" and more" if len(stray) > 5 else "")
                      + ". Its lines would be missing from the release notes. Put them under the new version.")
    return errors


def git_problems(version_name, tag, changelog_text, root=ROOT, allow_edit=None, warnings=None, require_tag=False):
    """Return error messages from the git checks for a release tagged `tag`: see the module docstring.

    allow_edit and warnings are passed on to released_part_problems. require_tag makes a missing tag an error."""
    cs = _changelog_module()
    head_code, head = _git(root, "rev-parse", "HEAD")
    if head_code != 0:
        return [f"cannot read git ({head}). A release is built from a clone of the repository with its tags (git fetch --tags)."]
    head = head.strip()
    errors = []
    expected = f"v{version_name}"
    if tag == expected:
        code, pointed = _git(root, "rev-parse", "-q", "--verify", f"refs/tags/{tag}^{{commit}}")
        if code != 0 and require_tag:
            errors.append(f"tag {tag} does not exist in this clone. The Play bundle is built from the tagged commit: publish the GitHub "
                          f"release first (or create the tag on HEAD, {head[:12]}), then run git fetch --tags and build again.")
        if code == 0 and pointed.strip() != head:
            errors.append(f"tag {tag} already exists and points at {pointed.strip()[:12]}, not at HEAD ({head[:12]}). "
                          "Build from the commit the tag names, or delete the tag if it was a mistake.")
    this = _version_tuple(version_name)
    if this is None:
        return errors + [f"versionName {version_name} is not X.Y.Z, so the previous release tag cannot be found"]
    code, listing = _git(root, "tag", "--list")
    if code != 0:
        return errors + [f"cannot list the git tags ({listing}). Run git fetch --tags."]
    earlier = [(_version_tuple(name[1:]), name) for name in listing.split() if RELEASE_TAG.match(name)]
    earlier = [item for item in earlier if item[0] < this]
    if not earlier:
        return errors + [f"no release tag vX.Y.Z below {version_name} exists in this clone, so the released CHANGELOG.md sections "
                         "cannot be compared. Run git fetch --tags."]
    previous = max(earlier)[1]
    code, old_text = _git(root, "show", f"{previous}:CHANGELOG.md")
    if code != 0:
        return errors + [f"cannot read CHANGELOG.md at {previous} ({old_text})"]
    return errors + released_part_problems(version_name, changelog_text, old_text, previous, allow_edit, warnings)


# Every place the build packs into the APK besides compiled code: app/src, and the files copyLegalAssets copies into the assets
# (app/build.gradle.kts). An ignored file in any of them reaches the signed APK.
PACKED_PATHS = ("app/src", "licenses", "LICENSE", "NOTICE")


def tree_problems(root=ROOT):
    """Return error messages when git status shows any change, an untracked file, an ignored file in a place the build packs,
    or a file git has been told to stop watching, or when git status cannot be read.

    Both status calls name --untracked-files=all, so a status.showUntrackedFiles=no setting cannot hide a file, and
    core.excludesFile is pinned to nothing (see _git). The clone's .git/info/exclude cannot be switched off, so the untracked
    files are listed a second time with git ls-files, which reads only the repository's own .gitignore files: a file that
    only a local exclude hides (a buildSrc folder, say) is found there. An ignored file is found in PACKED_PATHS whichever
    exclude source matched it: app/src/main/jniLibs/ is ignored by the repository itself, and the Android Gradle plugin
    packages it by default. Ignored files elsewhere (artifacts/, build/) are not packed. app/build/generated/legalAssets is
    one of those, which the Copy task never cleans: scripts/build-release.sh deletes it before it builds. A file marked
    assume-unchanged or skip-worktree never shows in git status at all, so git ls-files -v is read for those marks."""
    unreadable = "cannot read git status ({}). A release is built from a clone of the repository."
    code, out = _git(root, "status", "--porcelain=v1", "--untracked-files=all", "--ignore-submodules=none")
    if code != 0:
        return [unreadable.format(out)]
    changes = [line for line in out.splitlines() if line.strip()]
    if changes:
        return [f"the tree has {len(changes)} uncommitted or untracked change(s), for example: {changes[0].strip()}. "
                "They would be compiled into the signed APK while the tag shows a clean commit. Commit, stash or remove them."]
    code, out = _git(root, "ls-files", "--others", "--exclude-per-directory=.gitignore")
    if code != 0:
        return [unreadable.format(out)]
    hidden_untracked = [line for line in out.splitlines() if line.strip()]
    if hidden_untracked:
        return [f"the tree has {len(hidden_untracked)} untracked file(s) that only a local excludes file hides (.git/info/exclude), "
                f"for example: {hidden_untracked[0].strip()}. The build would use them while the tag shows a clean commit. "
                "Remove them, or take the line out of .git/info/exclude."]
    code, out = _git(root, "ls-files", "-v")
    if code != 0:
        return [unreadable.format(out)]
    hidden = [line for line in out.splitlines() if line[:1] == "S" or line[:1].islower()]
    if hidden:
        return [f"{len(hidden)} file(s) are marked assume-unchanged or skip-worktree, so git status cannot show edits to them, "
                f"for example: {hidden[0][2:].strip()}. Local edits would be compiled into the signed APK while the tag shows "
                "a clean commit. Undo it with git update-index --no-assume-unchanged or --no-skip-worktree."]
    code, out = _git(root, "status", "--porcelain=v1", "--untracked-files=all", "--ignore-submodules=none", "--ignored=matching",
                     "--", *PACKED_PATHS)
    if code != 0:
        return [unreadable.format(out)]
    ignored = [line for line in out.splitlines() if line.startswith("!!")]
    if ignored:
        return [f"the tree has {len(ignored)} ignored file(s) in a place the build packs ({', '.join(PACKED_PATHS)}), for example: "
                f"{ignored[0][2:].strip()}. The build packs them into the signed APK while the tag shows a commit without them. Remove them."]
    return []


def last_upload(text):
    """Return the highest versionCode in the table under the 'Last Play upload' heading, or None when empty."""
    lines = text.splitlines()
    start = next((i for i, line in enumerate(lines) if line.startswith("#") and HEADING in line.lower()), None)
    if start is None:
        raise SystemExit("docs/RELEASING.md has no 'Last Play upload' heading")
    codes = []
    for line in lines[start + 1:]:
        if line.startswith("#"):
            break
        cells = [c.strip() for c in line.strip().strip("|").split("|")]
        if not line.strip().startswith("|") or not cells:
            continue
        if cells[0].isdigit():
            codes.append(int(cells[0]))
        elif not (cells[0].lower() == "versioncode" or set(cells[0]) <= set("-: ")):
            raise SystemExit(f"cannot read this row of the Last Play upload table: {line.strip()}")
    return max(codes) if codes else None


def check(version_code, last):
    """Return an error message, or None when version_code may be built."""
    if last is not None and version_code <= last:
        return (f"versionCode {version_code} is not above the last Play upload ({last}). "
                f"Raise versionCode in app/build.gradle.kts.")
    return None


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--gradle", type=Path, default=DEFAULT_GRADLE)
    parser.add_argument("--doc", type=Path, default=DEFAULT_DOC)
    parser.add_argument("--release", action="store_true", help="also check the CHANGELOG heading (and the tag, with --tag)")
    parser.add_argument("--tag", help="the tag the release will use; must equal v<versionName> (needs --release)")
    parser.add_argument("--require-tag", action="store_true", help="the tag must already exist and point at HEAD (needs --tag)")
    parser.add_argument("--clean-tree", action="store_true", help="fail when git status shows a change (needs --release)")
    parser.add_argument("--git-root", type=Path, default=ROOT, help="the repository the git checks read (default: this one)")
    parser.add_argument("--changelog", type=Path, default=DEFAULT_CHANGELOG)
    parser.add_argument("--no-play-table", action="store_true", help="skip the Last Play upload table check")
    args = parser.parse_args(argv)
    if (args.tag is not None or args.clean_tree) and not args.release:
        parser.error("--tag and --clean-tree need --release")
    if args.require_tag and args.tag is None:
        parser.error("--require-tag needs --tag")
    failed = False
    if args.release:
        gradle_text = args.gradle.read_text()
        name = gradle_version_name(gradle_text)
        changelog_text = args.changelog.read_text()
        errors, notes = release_problems(name, changelog_text, args.tag)
        if args.tag is not None:
            errors += git_problems(name, args.tag, changelog_text, args.git_root, os.environ.get(OVERRIDE_VARIABLE), notes,
                                   args.require_tag)
        if args.clean_tree:
            errors += tree_problems(args.git_root)
        for message in errors:
            print(message, file=sys.stderr)
        for message in notes:
            print(message, file=sys.stderr)
        if errors:
            failed = True
        else:
            shown = args.changelog.resolve()
            shown = shown.relative_to(ROOT) if shown.is_relative_to(ROOT) else shown
            print(f"release {name}: checked {shown}, heading found" + (f", tag {args.tag} matches" if args.tag is not None else ", no tag given")
                  + ((f", released sections edited on purpose ({OVERRIDE_VARIABLE})" if os.environ.get(OVERRIDE_VARIABLE)
                      else ", released sections unchanged since the previous tag") if args.tag is not None else "")
                  + (", tree clean" if args.clean_tree else ""))
    if not args.no_play_table:
        code = gradle_version_code(args.gradle.read_text())
        last = last_upload(args.doc.read_text())
        error = check(code, last)
        if error:
            print(error, file=sys.stderr)
            return 1
        print(f"read {args.doc}")
        print(f"versionCode {code} is above the last Play upload ({last if last is not None else 'none recorded'})")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())

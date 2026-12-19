#!/usr/bin/env python3
"""Check repository-relative Markdown links and heading fragments offline."""

from html import unescape
import os
from pathlib import Path
import re
import subprocess
import sys
from urllib.parse import unquote, urlsplit


FENCE = re.compile(r"^ {0,3}(`{3,}|~{3,})")
CODE = re.compile(r"(`+)[^\n]*?\1")
COMMENT_OR_CODE = re.compile(CODE.pattern + r"|<!--[\s\S]*?(?:-->|\Z)")
LABEL = r"((?:[^\[\]\\]|\\.|\[[^\[\]]*\])*)"
DEST = r"(<[^>]+>|(?:[^\s()]|\([^()]*\))+)"
LINK = re.compile(r"(?<!\\)\[" + LABEL + r"\]\(\s*" + DEST + r"""(?:\s+["'][^)]*["'])?\s*\)""")
REFERENCE = re.compile(r"^ {0,3}\[[^\]]+\]:\s*" + DEST)
HTML_LINK = re.compile(r"""<(?:a|img)\b[^>]*?\s(?:href|src)=["']([^"']+)["']""", re.I)
CUSTOM = re.compile(r"""<a\b[^>]*?\s(?:name|id)=["']([^"']+)["']""", re.I)


def prose(text):
    """Skip examples while keeping the original line numbers for diagnostics."""
    lines = text.splitlines()
    fence = None
    for i, line in enumerate(lines):
        if fence:
            if re.fullmatch(r" {0,3}" + fence + r"\s*", line):
                fence = None
        elif match := FENCE.match(line):
            marker = match[1]
            fence = marker[0] + "{%d,}" % len(marker)
        elif not line.startswith(("    ", "\t")):
            continue
        lines[i] = ""
    # A literal <!-- in a code sample must not hide subsequent links.
    visible = COMMENT_OR_CODE.sub(
        lambda m: m[0] if m[1] else "\n" * m[0].count("\n"), "\n".join(lines),
    )
    return enumerate(visible.splitlines(), 1)


def anchors(text: str) -> set[str]:
    """Collect explicit anchors and GitHub-style IDs for single-line headings."""
    result = set()
    previous = ""
    previous_number = 0
    for number, line in prose(text):
        result.update(CUSTOM.findall(CODE.sub("", line)))
        heading = re.match(r"^ {0,3}#{1,6}\s+(.+)", line)
        if heading:
            title = re.sub(r"\s+#+\s*$", "", heading[1])
        elif previous and previous_number == number - 1 and re.fullmatch(r" {0,3}(?:=+|-+)\s*", line):
            title = previous
        else:
            previous, previous_number = line.strip(), number
            continue
        title = LINK.sub(r"\1", title)
        title = unescape(re.sub(r"<[^>]+>", "", title))
        slug = re.sub(r"[^\w -]", "", title.strip().lower()).replace(" ", "-")
        name = slug
        suffix = 0
        while name in result:
            suffix += 1
            name = f"{slug}-{suffix}"
        result.add(name)
    return result


def links(text):
    for number, line in prose(text):
        line = CODE.sub("", line)
        for match in LINK.finditer(line):
            yield number, match[2].strip("<>")
            for image in LINK.finditer(match[1]):  # [![alt](image)](destination)
                yield number, image[2].strip("<>")
        if definition := REFERENCE.match(line):
            yield number, definition[1].strip("<>")
        for target in HTML_LINK.findall(line):
            yield number, target


def check(root: Path) -> list[str]:
    # Include unignored candidates before staging. No history is needed on shallow CI checkouts.
    names = subprocess.check_output(
        ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"], cwd=root
    )
    paths = {Path(os.fsdecode(name)) for name in names.split(b"\0") if name}
    files = {p for p in paths if (root / p).is_file() and not (root / p).is_symlink()}
    directories = {parent for path in files for parent in path.parents}
    documents = {
        p: (root / p).read_text(encoding="utf-8")
        for p in sorted(files) if p.suffix.lower() == ".md"
    }
    ids = {path: anchors(text) for path, text in documents.items()}
    errors = []
    for source, text in documents.items():
        for number, raw in links(text):
            try:
                url = urlsplit(unescape(raw))
                if url.scheme or url.netloc:
                    continue
                local = unquote(url.path, errors="strict")
                fragment = unquote(url.fragment, errors="strict")
            except ValueError:
                errors.append(f"{source}:{number}: invalid link {raw}")
                continue
            target = Path(os.path.normpath(source.parent / local)) if local else source
            if target not in files and target not in directories:
                errors.append(f"{source}:{number}: missing target {raw}")
            elif target in ids and fragment and fragment not in ids[target]:
                errors.append(f"{source}:{number}: missing anchor {raw}")
    return errors


if __name__ == "__main__":
    problems = check(Path(__file__).resolve().parents[1])
    for problem in problems:
        print(problem, file=sys.stderr)
    sys.exit(bool(problems))

#!/usr/bin/env python3
"""Check Markdown documents for inline figures with local relative paths.

Rules checked per document:
  1. missing-inline-figures : Document describes structure/flow/comparison/data
                              (or has sibling image files) yet embeds 0 images.
  2. absolute-image-path    : Image target uses ~/..., file://, http(s)://,
                              drive letter (C:/...), or POSIX root (/...).
  3. image-outside-doc-dir  : Relative image target escapes the document's
                              directory (e.g. ../foo.png).
  4. broken-image-link      : Relative image target does not exist on disk.
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
from pathlib import Path, PurePosixPath
import re
import sys
from urllib.parse import unquote


IMAGE_EXTS = {'.png', '.jpg', '.jpeg', '.svg', '.webp', '.gif'}

MD_IMG_RE = re.compile(r'!\[[^\]]*\]\((<[^>]+>|[^)\s]+)(?:\s+["\'][^"\']*["\'])?\)')
HTML_IMG_RE = re.compile(r'<img\b[^>]*\bsrc=["\']([^"\']+)["\']', re.IGNORECASE)
WIKI_IMG_RE = re.compile(r'!\[\[([^\]|#]+)(?:\|[^\]]*)?\]\]')

FENCE_START_RE = re.compile(r'^\s*(`{3,}|~{3,})(.*)$')
DRIVE_ABS_RE = re.compile(r'^[A-Za-z]:[/\\]')

STRUCTURE_KW_RE = re.compile(
    r'(架构|结构图|流程图|时序图|状态机|拓扑|对比|对照|量化|实测|数据|architecture|workflow|pipeline|comparison|benchmark)',
    re.IGNORECASE,
)
ARROW_RE = re.compile(r'(->|-->|=>|→)')


@dataclass(frozen=True)
class Issue:
    path: Path
    line: int
    rule: str
    message: str

    def format(self) -> str:
        return f'{self.path}:{self.line}: [{self.rule}] {self.message}'


def _strip_brackets(raw: str) -> str:
    s = raw.strip()
    if s.startswith('<') and s.endswith('>') and len(s) >= 2:
        return s[1:-1].strip()
    return s


def _is_absolute_or_remote(target: str) -> bool:
    t = target.strip()
    if not t:
        return False
    if t.startswith(('~/', '~\\', '/', '\\\\')):
        return True
    if re.match(r'^(file|https?|data):', t, re.IGNORECASE):
        return True
    if DRIVE_ABS_RE.match(t):
        return True
    return False


def _sibling_images(doc_dir: Path) -> list[Path]:
    found: list[Path] = []
    for sub in (doc_dir, doc_dir / 'figs', doc_dir / 'assets'):
        if sub.is_dir():
            for p in sorted(sub.iterdir()):
                if p.is_file() and p.suffix.lower() in IMAGE_EXTS:
                    found.append(p)
    return found


def _iter_non_fenced_lines(lines: list[str]):
    """Yield (1-based line_no, line_text, has_mermaid_fence) skipping code fences."""
    fence_char = None
    fence_len = 0
    for idx, line in enumerate(lines, 1):
        m = FENCE_START_RE.match(line)
        if fence_char is None:
            if m:
                marker, info = m.group(1), m.group(2).strip().lower()
                fence_char = marker[0]
                fence_len = len(marker)
                if info.startswith('mermaid'):
                    yield idx, line, True
                continue
            yield idx, line, False
        else:
            if m and m.group(1)[0] == fence_char and len(m.group(1)) >= fence_len and not m.group(2).strip():
                fence_char = None
                fence_len = 0


def check_document(doc_path: Path) -> list[Issue]:
    issues: list[Issue] = []
    text = doc_path.read_text(encoding='utf-8', errors='replace')
    lines = text.splitlines()
    doc_dir = doc_path.resolve().parent

    embeds: list[tuple[int, str]] = []
    mermaid_lines: list[int] = []
    non_fence_lines: list[str] = []

    for lineno, line, is_mermaid in _iter_non_fenced_lines(lines):
        if is_mermaid:
            mermaid_lines.append(lineno)
            continue
        non_fence_lines.append(line)
        for m in MD_IMG_RE.finditer(line):
            embeds.append((lineno, _strip_brackets(m.group(1))))
        for m in HTML_IMG_RE.finditer(line):
            embeds.append((lineno, m.group(1).strip()))
        for m in WIKI_IMG_RE.finditer(line):
            embeds.append((lineno, m.group(1).strip()))

    for lineno, raw_target in embeds:
        target = unquote(raw_target)
        if _is_absolute_or_remote(target):
            issues.append(
                Issue(
                    doc_path,
                    lineno,
                    'absolute-image-path',
                    f'image path must be relative to document directory, got {raw_target!r}',
                )
            )
            continue

        norm = target.replace('\\', '/')
        parts = PurePosixPath(norm).parts
        if '..' in parts:
            issues.append(
                Issue(
                    doc_path,
                    lineno,
                    'image-outside-doc-dir',
                    f'image path escapes document directory: {raw_target!r}',
                )
            )
            continue

        resolved = (doc_dir / norm).resolve()
        try:
            resolved.relative_to(doc_dir)
        except ValueError:
            issues.append(
                Issue(
                    doc_path,
                    lineno,
                    'image-outside-doc-dir',
                    f'image resolves outside document directory: {raw_target!r}',
                )
            )
            continue

        if not resolved.is_file():
            issues.append(
                Issue(
                    doc_path,
                    lineno,
                    'broken-image-link',
                    f'referenced image file does not exist: {raw_target!r}',
                )
            )

    if not embeds:
        siblings = _sibling_images(doc_dir)
        body_text = '\n'.join(non_fence_lines)
        table_seps = len(re.findall(r'^\|(?:\s*:?-+:?\s*\|)+', body_text, re.MULTILINE))
        arrows = len(ARROW_RE.findall(body_text))
        has_kw = bool(STRUCTURE_KW_RE.search(body_text))
        is_substantive = len(lines) >= 30

        reasons: list[str] = []
        if siblings:
            sample = ', '.join(p.name for p in siblings[:3])
            reasons.append(f'{len(siblings)} sibling image(s) exist ({sample})')
        if mermaid_lines:
            reasons.append(f'{len(mermaid_lines)} mermaid text block(s) without rendered figure')
        if is_substantive and (table_seps >= 1 or arrows >= 3 or has_kw):
            signals = []
            if table_seps >= 1:
                signals.append(f'{table_seps} table(s)')
            if arrows >= 3:
                signals.append(f'{arrows} flow arrows')
            if has_kw:
                signals.append('structure/flow/comparison/data content')
            reasons.append(', '.join(signals))

        if reasons:
            issues.append(
                Issue(
                    doc_path,
                    1,
                    'missing-inline-figures',
                    f'0 inline figures found ({"; ".join(reasons)})',
                )
            )

    return issues


def collect_markdown_files(targets: list[Path]) -> list[Path]:
    files: list[Path] = []
    for target in targets:
        if target.is_file():
            if target.suffix.lower() == '.md':
                files.append(target)
        elif target.is_dir():
            for p in sorted(target.rglob('*.md')):
                if p.name.upper() == 'MANIFEST.MD':
                    continue
                files.append(p)
    return files


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description='Check Markdown documents for inline figures with relative paths.'
    )
    parser.add_argument('paths', nargs='*', type=Path, help='Markdown files or directories to scan')
    parser.add_argument('--root', type=Path, help='Directory to scan recursively')
    args = parser.parse_args(argv)

    targets: list[Path] = list(args.paths)
    if args.root is not None:
        targets.append(args.root)
    if not targets:
        parser.error('provide at least one file/directory or --root')

    missing_targets = [t for t in targets if not t.exists()]
    if missing_targets:
        for t in missing_targets:
            print(f'Error: path does not exist: {t}', file=sys.stderr)
        return 2

    docs = collect_markdown_files(targets)
    all_issues: list[Issue] = []
    for doc in docs:
        all_issues.extend(check_document(doc))

    for issue in all_issues:
        print(issue.format())

    print(f'Checked {len(docs)} document(s), found {len(all_issues)} issue(s).')
    return 1 if all_issues else 0


if __name__ == '__main__':
    raise SystemExit(main())

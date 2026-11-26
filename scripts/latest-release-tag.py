#!/usr/bin/env python3
"""Select the latest release ref from git ls-remote --tags output."""
import re
import sys

PATTERN = re.compile(r'v?(\d+)\.(\d+)\.(\d+)(?:\.(\d+))?(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?\Z')

def key(tag):
    match = PATTERN.fullmatch(tag)
    if not match:
        return None
    core = tuple(int(x or 0) for x in match.group(1, 2, 3, 4))
    pre = match.group(5)
    identifiers = tuple((0, int(x)) if x.isdigit() else (1, x) for x in pre.split('.')) if pre else ()
    return core, pre is None, identifiers

tags = set()
for line in sys.stdin:
    fields = line.rstrip('\n').split('\t', 1)
    if len(fields) != 2 or not fields[1].startswith('refs/tags/'):
        continue
    tag = fields[1][len('refs/tags/'):].removesuffix('^{}')
    if key(tag) is not None:
        tags.add(tag)
if tags:
    print(max(sorted(tags), key=key))

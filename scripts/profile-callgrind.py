"""Summarize exclusive Callgrind instruction counts by generated C++ statement.

Usage: python scripts/profile-callgrind.py callgrind.out > summary.json
Requires the generated source files referenced by the profile to still exist.
Component labels are a source-symbol heuristic, not independent RTL timings.
"""
import collections
import json
import pathlib
import re
import sys


def summarize(path):
    files = {}
    costs = collections.Counter()
    current_file = ""
    position = 0
    call_cost = False
    total = 0
    for line in pathlib.Path(path).read_text().splitlines():
        if line.startswith("positions:") and line != "positions: line":
            raise ValueError("Only line-position profiles are supported")
        if line.startswith("events:") and line.split()[1] != "Ir":
            raise ValueError("Ir must be the first event")
        # Client-request dumps can have wrapped summary deltas after ZERO_STATS.
        # The trailing totals record is the authoritative exclusive event sum.
        if line.startswith(("summary:", "totals:")):
            total = int(line.split()[1])
        match = re.match(r"(fl|fi|fe|cfl|cfi)=\((\d+)\)(?: (.*))?$", line)
        if match:
            kind, key, name = match.groups()
            if name is not None:
                files[key] = name
            if not kind.startswith("c"):
                current_file = files[key]
            continue
        if line.startswith("calls="):
            call_cost = True
            continue
        if not re.match(r"^[*+\-\d]", line):
            continue
        fields = line.split()
        token = fields[0]
        if token != "*":
            position = position + int(token) if token[0] in "+-" else int(token)
        if not call_cost:
            costs[current_file, position] += int(fields[1])
        call_cost = False

    if total <= 0 or sum(costs.values()) != total:
        raise ValueError(f"Instruction accounting mismatch: {sum(costs.values())} != {total}")
    groups = collections.Counter()
    statements = collections.Counter()
    source_cache = {}
    for (filename, number), count in costs.items():
        if "VNativeConsole" not in filename or not filename.endswith(".cpp"):
            groups["runtime/adapter/headers"] += count
            continue
        if filename not in source_cache:
            source_cache[filename] = pathlib.Path(filename).read_text().splitlines()
        source = source_cache[filename]
        if not 0 < number <= len(source):
            groups["generated/unclassified"] += count
            continue
        # Extend continuation lines to their C++ statement boundaries.
        start, end = number - 1, number - 1
        while start > 0 and not source[start - 1].rstrip().endswith((";", "{", "}")):
            start -= 1
        while end + 1 < len(source) and not source[end].rstrip().endswith((";", "{", "}")):
            end += 1
        statement = " ".join(s.strip() for s in source[start:end + 1])
        names = sorted(set(re.findall(r"NativeConsole__DOT__(cpu|ppu|apu|mixer|bus|dma)__", statement)))
        label = "+".join(names) if names else "generated/top-or-unclassified"
        groups[label] += count
        statements[filename, start + 1, statement] += count
    return {
        "total_ir": total,
        "exclusive_ir_check": sum(costs.values()),
        "note": "Source-symbol grouping; mixed statements stay mixed. Ir is not CPU time.",
        "groups": [{"component": k, "ir": v, "percent": round(100 * v / total, 3)}
                   for k, v in groups.most_common()],
        "top_statements": [{"file": f, "line": n, "ir": v,
                            "percent": round(100 * v / total, 3), "source": s}
                           for (f, n, s), v in statements.most_common(30)],
    }


if __name__ == "__main__":
    print(json.dumps(summarize(sys.argv[1]), indent=2))

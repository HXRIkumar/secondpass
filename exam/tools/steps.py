#!/usr/bin/env python3
"""Turns the step record of one case run into a file that can be committed.

The record (trace.jsonl, written by `case --out`) holds everything the model was shown, which
includes the wording of the official rules, and that wording may not be redistributed. This
keeps every step as it is and replaces the text the model saw with its sections and their sizes.

    python3 exam/tools/steps.py <trace.jsonl> <out.json>
"""
import json
import re
import sys


def sections(saw):
    out, name, size = [], None, 0
    for line in saw.split("\n"):
        if re.match(r"^[A-Z][A-Z' \-]{6,}", line):
            if name:
                out.append({"section": name, "characters": size})
            name, size = re.split(r"[:(]", line)[0].strip(), 0
        size += len(line) + 1
    if name:
        out.append({"section": name, "characters": size})
    return out


def main(trace, out):
    steps = []
    with open(trace, encoding="utf-8") as f:
        for line in f:
            s = json.loads(line)
            if isinstance(s.get("saw"), str):
                s["saw"] = sections(s["saw"])
            steps.append(s)
    with open(out, "w", encoding="utf-8") as f:
        json.dump({"what": "Every step of one case run. Where the model was asked, 'saw' lists the sections of "
                           "what it was shown and their sizes; the text itself is left out because it quotes "
                           "the official rules.", "steps": steps}, f, indent=1, ensure_ascii=False)
        f.write("\n")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    main(sys.argv[1], sys.argv[2])

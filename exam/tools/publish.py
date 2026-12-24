#!/usr/bin/env python3
"""Copies the score of one exam run into results/exam/, so that it can be committed.

A run folder under exam/runs/ is not committed: it holds every answer, and its command line
names folders on the machine that ran it. This keeps the score table as it is and the score
file with every folder path in the command cut down to its last part.

    python3 exam/tools/publish.py exam/runs/dev-full-c571661 [more runs ...]
    python3 exam/tools/publish.py --settings SECONDPASS_LLM_FAULT=careless exam/runs/dev-full-careless-c571661

A run records its command but not the environment around it. --settings writes down what was
set outside the command (a planted model fault, memory switched on), so the file says how it
was made.
"""
import json
import os
import re
import shutil
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))


def publish(run_dir, out_dir, settings=None):
    name = os.path.basename(os.path.normpath(run_dir))
    with open(os.path.join(run_dir, "results.json"), encoding="utf-8") as f:
        res = json.load(f)
    res["command"] = re.sub(r"(?<![\w.])/(?:[^/\s]+/)+", "", res.get("command", ""))
    if settings:
        res["settings"] = settings
    os.makedirs(out_dir, exist_ok=True)
    with open(os.path.join(out_dir, name + ".json"), "w", encoding="utf-8") as f:
        json.dump(res, f, indent=1, ensure_ascii=False)
        f.write("\n")
    shutil.copyfile(os.path.join(run_dir, "results.txt"), os.path.join(out_dir, name + ".txt"))
    return name


if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit(__doc__)
    args = sys.argv[1:]
    settings = None
    if args[0] == "--settings":
        settings, args = args[1], args[2:]
    for run in args:
        print(publish(run, os.path.join(ROOT, "results", "exam"), settings))

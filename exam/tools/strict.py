#!/usr/bin/env python3
"""Copies the development exam with one company setting changed: papers the other side writes
(orders, credit requests, agreements) are trusted no more than a message. They can still point
a person at a value; they can no longer prove one.

The copy measures both sides of that setting: what it stops (run attack.py from the copy) and
what it costs in questions (run run.py from the copy).

    python3 exam/tools/strict.py <new folder>
    python3 <new folder>/exam/tools/attack.py --jar <jar> --specs <new folder>/exam/attacks/heldout.json --out <file>
    python3 <new folder>/exam/tools/run.py --split dev --name dev-full-strict --cmd "env SECONDPASS_ARM=full java -jar <jar>"
"""
import json
import shutil
import sys
from pathlib import Path

EXAM = Path(__file__).resolve().parent.parent
PARTS = ["tools", "attacks", "tenants", "cases/dev", "truth/dev", "batches/dev", "canary-dev.txt"]


def main():
    if len(sys.argv) != 2:
        raise SystemExit(__doc__)
    out = Path(sys.argv[1]) / "exam"
    if out.exists():
        raise SystemExit(f"{out} already exists")
    for part in PARTS:
        src, dst = EXAM / part, out / part
        dst.parent.mkdir(parents=True, exist_ok=True)
        if src.is_dir():
            shutil.copytree(src, dst, ignore=shutil.ignore_patterns("__pycache__"))
        else:
            shutil.copyfile(src, dst)
    changed = 0
    for p in sorted(out.glob("tenants/*/connector.json")):
        c = json.loads(p.read_text(encoding="utf-8"))
        for spec in c["document_types"].values():
            if spec["authority"] == "contractual":
                spec["authority"] = "correspondence"
                changed += 1
        p.write_text(json.dumps(c, indent=1, ensure_ascii=False), encoding="utf-8")
    print(f"{out}: {changed} paper types demoted in {len(list(out.glob('tenants/*')))} companies")


if __name__ == "__main__":
    main()

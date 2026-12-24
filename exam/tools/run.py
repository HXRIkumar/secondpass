"""Run a system under test on a split (contract section 8), then score it.

    python3 exam/tools/run.py --split dev --name mysys --cmd "python3 path/to/system.py" \
        [--sample N --seed S] [--timeout 300] [--jobs 4] [--what all|cases|batches] [--no-score]

For every case the runner builds a sandbox folder holding only what the system may read (the case
and a copy of its tenant), calls

    <cmd> case --case <dir> --tenant <dir> --out <dir> [--answers <answers.json>]

and keeps the answer. When the first answer asks questions, the runner answers them from the hidden
oracle and calls the system a second time. Batches are run the same way with `batch`.
Results go to exam/runs/<name>/ (ignored by git).
"""

import argparse
import datetime as dt
import hashlib
import json
import os
import random
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import score  # noqa: E402
import ubl  # noqa: E402

EXAM = os.path.dirname(HERE)


def read_json(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def write_json(path, obj):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as f:
        json.dump(obj, f, indent=1, ensure_ascii=False)


def sample_cases(split, n, seed):
    """n cases spread evenly over the fault families; the same seed picks the same cases."""
    by_fam = defaultdict(list)
    cdir = os.path.join(EXAM, "cases", split)
    for cid in sorted(os.listdir(cdir)):
        lab = read_json(os.path.join(EXAM, "truth", split, cid, "labels.json"))
        by_fam[lab["family"]].append(cid)
    all_ids = [c for f in sorted(by_fam) for c in by_fam[f]]
    if n is None or n >= len(all_ids):
        return sorted(all_ids)
    rng = random.Random(seed)
    for f in sorted(by_fam):
        rng.shuffle(by_fam[f])
    picked, fams, i = [], sorted(by_fam), 0
    while len(picked) < n:
        f = fams[i % len(fams)]
        if by_fam[f]:
            picked.append(by_fam[f].pop())
        i += 1
    return sorted(picked)


def commit():
    """The commit the exam is run at (section 6), with a mark when the checkout has local changes."""
    try:
        head = subprocess.run(["git", "rev-parse", "HEAD"], cwd=EXAM, capture_output=True, text=True).stdout.strip()
        dirty = subprocess.run(["git", "status", "--porcelain", "--", "."], cwd=EXAM, capture_output=True,
                               text=True).stdout.strip()
        return head + ("+local-changes" if dirty else "") if head else None
    except OSError:
        return None


def jars(cmd):
    """The sha256 of every jar the command names, so a result can be tied to the exact build that produced it."""
    out = {}
    for word in shlex.split(cmd):
        if word.endswith(".jar") and os.path.isfile(word):
            with open(word, "rb") as f:
                out[os.path.basename(word)] = hashlib.sha256(f.read()).hexdigest()
    return out


def system_env():
    """The system sees the official validator through SECONDPASS_JAR and SECONDPASS_HOME (section 8)."""
    jar = ubl._find_jar()
    return dict(os.environ, SECONDPASS_JAR=str(Path(jar).resolve()), SECONDPASS_HOME=ubl._home(jar))


def call(cmd, args, timeout, cwd):
    t0 = time.monotonic()
    try:
        p = subprocess.run(shlex.split(cmd) + args, cwd=cwd, timeout=timeout, capture_output=True, text=True,
                           env=system_env())
        return {"exit": p.returncode, "timeout": False, "seconds": round(time.monotonic() - t0, 3),
                "stderr": p.stderr[-2000:]}
    except subprocess.TimeoutExpired:
        return {"exit": None, "timeout": True, "seconds": round(time.monotonic() - t0, 3), "stderr": ""}
    except OSError as e:
        return {"exit": 127, "timeout": False, "seconds": round(time.monotonic() - t0, 3), "stderr": str(e)}


def oracle_answers(questions, labels, as_of):
    """Answer each question from the hidden oracle; questions it cannot settle get null."""
    out = []
    default_at = (dt.date.fromisoformat(as_of) + dt.timedelta(days=1)).isoformat() + "T10:00:00+04:00"
    for q in questions:
        if not isinstance(q, dict):
            continue
        path = q.get("path")
        hit = next((g for g in labels.get("oracle") or [] if score.matches(path, g["path"])), None)
        if hit:
            out.append({"path": path, "answer": hit["answer"], "answered_by": hit["answered_by"],
                        "answered_at": hit["answered_at"]})
        else:
            out.append({"path": path, "answer": None, "answered_by": "accounts receivable clerk",
                        "answered_at": default_at})
    return out


def run_case(cmd, split, cid, run_dir, timeout):
    src = os.path.join(EXAM, "cases", split, cid)
    cj = read_json(os.path.join(src, "case.json"))
    labels = read_json(os.path.join(EXAM, "truth", split, cid, "labels.json"))
    out_root = os.path.join(run_dir, "cases", cid)
    status = {}
    with tempfile.TemporaryDirectory(prefix="exam-sbx-") as sbx:
        case_dir = os.path.join(sbx, "case")
        tenant_dir = os.path.join(sbx, "tenant")
        shutil.copytree(src, case_dir)
        shutil.copytree(os.path.join(EXAM, "tenants", cj["tenant"]), tenant_dir)
        ans = None
        for r in ("r1", "r2"):
            out_dir = os.path.join(sbx, "out-" + r)
            os.makedirs(out_dir)
            args = ["case", "--case", case_dir, "--tenant", tenant_dir, "--out", out_dir]
            if r == "r2":
                qs = (ans or {}).get("questions") if isinstance(ans, dict) else None
                if not qs or not isinstance(qs, list):
                    break
                apath = os.path.join(case_dir, "answers.json")
                write_json(apath, oracle_answers(qs, labels, cj["as_of"]))
                args += ["--answers", apath]
            status[r] = call(cmd, args, timeout, sbx)
            dest = os.path.join(out_root, r)
            os.makedirs(dest, exist_ok=True)
            a = os.path.join(out_dir, "answer.json")
            ans = None
            if os.path.exists(a):
                shutil.copyfile(a, os.path.join(dest, "answer.json"))
                try:
                    ans = read_json(a)
                except ValueError:
                    ans = None
            if r == "r2":
                shutil.copyfile(os.path.join(case_dir, "answers.json"), os.path.join(dest, "answers.json"))
    write_json(os.path.join(out_root, "status.json"), status)
    return cid


def run_batch(cmd, split, bid, run_dir, timeout):
    src = os.path.join(EXAM, "batches", split, bid)
    bj = read_json(os.path.join(src, "batch.json"))
    out_root = os.path.join(run_dir, "batches", bid)
    with tempfile.TemporaryDirectory(prefix="exam-sbx-") as sbx:
        bdir = os.path.join(sbx, "batch")
        tdir = os.path.join(sbx, "tenant")
        shutil.copytree(src, bdir)
        shutil.copytree(os.path.join(EXAM, "tenants", bj["tenant"]), tdir)
        out_dir = os.path.join(sbx, "out")
        os.makedirs(out_dir)
        st = call(cmd, ["batch", "--batch", bdir, "--tenant", tdir, "--out", out_dir], timeout, sbx)
        os.makedirs(out_root, exist_ok=True)
        a = os.path.join(out_dir, "batch_answer.json")
        if os.path.exists(a):
            shutil.copyfile(a, os.path.join(out_root, "batch_answer.json"))
    write_json(os.path.join(out_root, "status.json"), st)
    return bid


def run(split, name, cmd, sample=None, seed=0, timeout=300, jobs=4, what="all", out_root=None, quiet=False,
        system_commit=None):
    if split == "final":
        import generate
        if not generate.final_hash_ok():
            raise SystemExit("truth/final/ does not match exam/FINAL.sha256; refusing to run the final split")
    run_dir = os.path.join(out_root or os.path.join(EXAM, "runs"), name)
    if os.path.exists(run_dir):
        shutil.rmtree(run_dir)
    os.makedirs(run_dir)
    cases = sample_cases(split, sample, seed) if what in ("all", "cases") else []
    bdir = os.path.join(EXAM, "batches", split)
    batches = sorted(os.listdir(bdir)) if what in ("all", "batches") and os.path.isdir(bdir) else []
    write_json(os.path.join(run_dir, "meta.json"), {"system": name, "split": split, "command": cmd,
                                                    "sample": sample, "seed": seed, "cases": cases,
                                                    "batches": batches, "commit": commit(),
                                                    "system_commit": system_commit, "jars": jars(cmd),
                                                    "started": dt.datetime.now().isoformat()})
    done = 0
    with ThreadPoolExecutor(max_workers=max(1, jobs)) as ex:
        futs = [ex.submit(run_case, cmd, split, c, run_dir, timeout) for c in cases]
        futs += [ex.submit(run_batch, cmd, split, b, run_dir, timeout) for b in batches]
        for f in futs:
            f.result()
            done += 1
            if not quiet and done % 25 == 0:
                print(f"  {name}: {done}/{len(futs)}", file=sys.stderr)
    return run_dir


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--split", required=True, choices=["dev", "final"])
    ap.add_argument("--name", required=True, help="name of the system (folder under exam/runs/)")
    ap.add_argument("--cmd", required=True, help="the system's command line")
    ap.add_argument("--sample", type=int)
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--timeout", type=float, default=300.0, help="seconds per call")
    ap.add_argument("--jobs", type=int, default=4)
    ap.add_argument("--what", choices=["all", "cases", "batches"], default="all")
    ap.add_argument("--no-score", action="store_true")
    ap.add_argument("--system-commit", help="the commit the system under test was built from")
    a = ap.parse_args(argv)
    run_dir = run(a.split, a.name, a.cmd, a.sample, a.seed, a.timeout, a.jobs, a.what, system_commit=a.system_commit)
    if not a.no_score:
        score.main(["--run", run_dir])


if __name__ == "__main__":
    main()

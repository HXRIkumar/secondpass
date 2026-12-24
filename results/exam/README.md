# Exam results at the frozen build

Every exam number in the top-level `README.md`, in `EXPLAIN.md` and in `docs/` comes from a
file in this folder. All companies, invoices and documents are made up; the rules are the
official ones.

## The build

The system was frozen at commit `c571661` and built once into one jar. Each results file
records the commit, the jar's name and its SHA-256 under `run`.

One arm was added after the freeze: `full-nochecker`, at commit `30288f4`. That commit adds the
arm and changes nothing in how the other arms run. Its two files carry `30288f4` in their names,
and it sat each set once, the development set first.

- `run.system_commit` is the commit the jar was built from.
- `run.commit` is the commit of the working copy that held the exam tools during the run. For
  the final set that copy was clean, at `285da4c`. For the later development runs it ends in
  `+local-changes`: the tools that publish and tabulate results were written after the freeze
  and were in the folder as new files. The jar is the same in every run, as its SHA-256 shows.

## The files

`<set>-<arm>[-s<sample size>]-<commit>.json` holds the scores, the ranges and one row per case.
The `.txt` next to it is the scorer's printed summary. `python3 exam/tools/table.py
results/exam/final-*.json` prints the files as one table.

| Arm | What ran |
|---|---|
| `nothing` | Sends every invoice back unchanged |
| `kernel` | The search for provable corrections, no model |
| `full` | Search, then model, checker and second reader |
| `full-noreader` | `full` without the second reader |
| `full-noselect` | `full`, with the model shown everything linked to the invoice |
| `full-nokernel` | `full` without the search |
| `full-nochecker` | The search with its proofs, then the model writes straight into the invoice: no proofs asked of it, no checker, no second reader |
| `full-memory` | `full` given an empty memory folder at the start, cases run one at a time in order |
| `plain` | The same model and data and the official check's verdict after every attempt, told not to invent; no search, no proofs and no checker |
| `plain-hints` | `plain` plus the hints my system gets |
| `plain-strong` | `plain-hints` with more effort, more rounds and a self-review step |
| `full-down`, `full-careless`, `full-forging` | `full` with a planted fault in the model gateway |
| `plain-careless` | `plain` with the same careless fault |

Settings that were made outside the run command, such as a planted fault or the memory folder,
are in the `settings` field of the file.

## What to keep in mind when reading them

- **The final set was run once per arm.** No final arm was run a second time, and I did not
  read final cases or their true answers before or between the runs.
- **Three runs are samples, to keep the paid total inside my budget.** The file name carries
  the size, and `run.seed` the seed: `final-full-nokernel-s124` and `final-plain-strong-s124`
  (124 of 248 cases, seed 11), `dev-plain-strong-s20` (20 of 128, seed 7) and
  `dev-plain-careless-s48` (48 of 128, seed 7). Their ranges are wider, and they should be
  compared with the other arms on the same cases, not with the whole-set rows.
- **`cost_usd` is the list price of the tokens a case used.** Replies to a request that had
  been sent before came from a local store and were not paid for twice, so the money actually
  spent is lower. The real total is in `results/spend.json`.
- **`seconds` is wall-clock time with four cases running at once.** Several runs overlapped
  with other runs on the same laptop, which makes them slower than they would be alone. The
  runs that had the machine to themselves are the development `nothing`, `kernel`, `full`,
  `full-noreader` and `full-noselect`.
- **The reply store was on.** An arm that sends the model a request another arm already sent
  gets the same reply. That makes arms comparable and cheap, and it means two arms do not
  give two independent samples of the model.
- **Shares in the `.txt` reports come from a rate stored to four places.** 231 of 248 is
  93.1%, and those reports print it as 93.2. The documents and `exam/tools/table.py` work
  from the counts.

Earlier development runs, from before the freeze, are in `results/history/`.

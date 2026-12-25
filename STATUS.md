# Status

Last updated: 24 December 2026.

This file says where the project stands, so that work can be picked up from it alone. Every
number here comes from a file in `results/` or from a test in this repository.

## What SecondPass is

A finance agent that corrects rejected e-invoices and cannot invent a fact. Every change it
makes carries a proof, and a separate checker opens the evidence itself before a corrected
invoice can exist. What cannot be proved becomes a question for a person. The first country is
the UAE (PINT AE 1.0.5). A second set of official rules (Peppol BIS Billing 3.0.22 and 3.1.0)
runs through the same core for checking, version comparison and the forecast. The companies and
documents used for testing are made up. The rules are the official ones.

Start here: `README.md` for the short version, `docs/results.md` for every table, `EXPLAIN.md` for how it works from zero, `IDEAS.md`
for what I tried and dropped.

## Rules I do not break

- Rule files, compiled rules, official examples and rule wording are downloaded by
  `scripts/fetch-rules.sh` and never committed. Their publisher does not allow redistribution.
  Rule ids such as `ibr-175-ae` are fine. Screenshots and results files must not show rule
  wording.
- The API key stays in `.env`. It is never printed, logged or committed.
- Paid model use stays under 5 US dollars in total. The ledger in `var/spend/ledger.tsv`
  enforces a cap of 4.80 (`SECONDPASS_SPEND_CAP`). Spent so far: $3.65 in 5,528 calls (`results/spend.json`).
- No number appears in any document unless a results file in this repository holds it.
- The final exam set was run once per arm at the frozen commit. Do not tune against it. If the
  agent changes, the final set needs new cases before it can be used again.
- This repository is a cleaned copy of my private working repository, made on 25 December 2026.
  I took out the first version of one results file, which quoted official rule wording that I
  may not redistribute, and one line of a local ignore file. Every other file in every commit
  is unchanged. Commit ids in the results and documents are the ids from the working
  repository. Here the same commits are `c571661` → `dc99676`, `30288f4` → `6aa3494` and
  `a038d24` → `df5aa65`. Pull request numbers in merge commits refer to the working repository.

## What is built and merged

| Part | Where | State |
|---|---|---|
| Official rules in code (Saxon, schema gate) for two rule families | `src/main/java/dev/secondpass/rules`, `rulepacks.json` | works; all 674 and 711 of the European publisher's own unit tests give the expected result for the two versions |
| Rule-change radar and forecast | `radar/`, desk screen "Rule changes ahead" | works for PINT AE 1.0.4 to 1.0.5 and Peppol BIS 3.0.22 to 3.1.0 |
| Company data: records, documents, field mapping, trust order | `tenant/` | works |
| Proofs and the checker | `proof/` | works; the only way a corrected invoice comes into being |
| Search for provable corrections without a model | `agent/Kernel.java`, `agent/Arithmetic.java` | works |
| Agent loop, second reader, context selection, memory | `agent/` | works |
| Plain rivals and ablation arms | `agent/`, `SECONDPASS_ARM` | works |
| Model gateway: spend ledger, hard cap, retries, pause after failures, reply store, planted faults | `llm/` | works |
| One source mistake behind many failures, with replay on sent invoices | `sourcefix/` | works inside a closed set of fix kinds |
| Event log per company with a hash chain, outbox with idempotency keys | `store/`, `send/` | works; kill test and load test in `results/` |
| The desk (queue, case, proofs, steps, record, causes, rule changes ahead) | `desk/`, `web/` | works; screenshots in `docs/screens/` |
| Model-health check and drills | `canary` command, `scripts/model-health.sh` | works |
| The exam: generator, hidden truth, scorer, runner, attack replay | `exam/` | works; self-check in `results/exam-selfcheck.txt` |
| One-command start | `scripts/demo.sh` | works from a fresh clone (downloads rules, builds, serves) |

## Measured

All at commit `c571661`, model `gpt-6-luna`, except the checker-off arm, which was added afterwards at `30288f4`. Tables and notes are in `docs/results.md`; the files are
in `results/exam/`, `results/attacks/`, `results/model-health/`.

| What | Result | File |
|---|---|---|
| Final set, full agent | 230 of 248 solved (92.7%, range 88.8 to 95.4), 0 passed untrue (range 0.0 to 1.5%), 0 damaged | `results/exam/final-full-c571661.json` |
| Final set, plain agent | 97 solved (39.1%), 16 passed untrue (6.5%, range 4.0 to 10.2%), 6 damaged | `results/exam/final-plain-c571661.json` |
| Final set, strong plain agent, 124-case sample | 57 solved (46.0%), 12 passed untrue (9.7%) | `results/exam/final-plain-strong-s124-c571661.json` |
| Final set, search only | 181 solved (73.0%), no model | `results/exam/final-kernel-c571661.json` |
| Final set, no search, 124-case sample | 41 solved (33.1%), 0 passed untrue | `results/exam/final-full-nokernel-s124-c571661.json` |
| Final set, checker off the model (arm added later, at `30288f4`) | 197 solved (79.4%), 16 passed untrue (6.5%, range 4.0 to 10.2%), 0 damaged | `results/exam/final-full-nochecker-30288f4.json` |
| Final set, no second reader / no selection / with memory | 231 / 231 / 231 solved, 0 passed untrue in each | `results/exam/final-full-*.json` |
| Final batches | cause named 416 of 416, fixed 398, 0 of 144 accepted invoices harmed | `results/exam/final-full-c571661.json` |
| Development set, full agent | 122 of 128 solved (95.3%), 0 passed untrue | `results/exam/dev-full-c571661.json` |
| Development set, plain agent | 65 solved (50.8%), 12 passed untrue | `results/exam/dev-plain-c571661.json` |
| Development set, checker off the model | 97 solved (75.8%), 10 passed untrue | `results/exam/dev-full-nochecker-30288f4.json` |
| Model careless, forging or down, development set | 92 solved each time (the search's score), 0 passed untrue | `results/exam/dev-full-{careless,forging,down}-c571661.json` |
| Plain agent with a careless model, 48-case sample | 0 solved, 7 passed untrue | `results/exam/dev-plain-careless-s48-c571661.json` |
| Planted messages | 11 of 29 passed untrue before the checker rule, 0 of 29 after | `results/attacks/` |
| Held-out planted messages and papers, run once | 11 of 32 passed untrue (all through a planted order, credit request or agreement), 13 solved, 8 asked; 2 of 2 forged certificates believed | `results/attacks/heldout-c571661.json` |
| Model-health drills | every planted fault raised the alarm, no healthy run did | `results/model-health/drills.json` |
| Paid model spend | 5,528 calls, $3.65 in total | `results/spend.json` |

## Known weak points

The full list is part 11 of `EXPLAIN.md`. The ones that matter most:

- On the final set 13 of the 18 unsolved cases ended with a question whose answer was in the
  company's data, and an emirate named only in a trade licence was found in 1 of 5 cases.
- A forged official document is trusted. The system proves a value came from the company's
  records or documents, not that those are genuine.
- A planted purchase order, credit request or service agreement is believed for a due date, a
  tariff code, an exemption code or a credit note's reference (11 of 32 held-out attacks). Not
  built: where a paper came from, and a rule for two papers that disagree. `exam/tools/strict.py`
  builds a copy of the exam where these papers rank as messages; that run is not done.
- The second reader is the same model as the first, so the two can be wrong together.
- The second country stops at checking, comparison and forecast. Corrections are measured for
  the UAE only, and `Arithmetic.java` still carries UAE knowledge.
- The desk has a demo sign-in without passwords and listens on the local machine only.
- The load test of the whole pipeline uses a stand-in for the model.
- Every company and document is synthetic.

## Not built

Earned trust (letting a proven class of correction through without a person), memory that
expires when rules change, a small trained model, automatic rework after a buyer's rejection (the rejection is recorded on
the case and a corrected version can be approved and sent, but nothing starts that correction
by itself), real sign-in for the desk.

## How to run

```bash
scripts/demo.sh              # the desk on http://127.0.0.1:8800, full agent if a key is in .env
scripts/demo.sh --no-model   # the same without any paid call
```

Needs Java 25, Maven, Python 3, `curl` and `unzip`. Other entry points:

```bash
export SECONDPASS_HOME=$PWD
java -jar target/secondpass-0.1.0.jar validate pint-ae 1.0.5 <invoice.xml>
java -jar target/secondpass-0.1.0.jar radar pint-ae 1.0.4 1.0.5 radar.json 600
java -jar target/secondpass-0.1.0.jar case --case <dir> --tenant <dir> --out <dir> --arm full
scripts/exam.sh dev full --name my-run          # one arm on the development set
scripts/model-health.sh <jar> <work folder>     # baseline and fault drills
python3 exam/tools/table.py results/exam/final-*.json
```

Arms: `nothing`, `kernel`, `plain`, `plain-hints`, `plain-strong`, `full`, `full-noreader`,
`full-noselect`, `full-nomemory`, `full-nokernel`, `full-nochecker`. Memory acts only when a folder is given
(`--memory <dir>` or `SECONDPASS_MEMORY`); `full-nomemory` forces it off and was never run on
its own. Tests: `mvn test` with `SECONDPASS_HOME`
set, otherwise the tests that need the rule files are skipped.

## What I would do next

1. Take the second country to corrections: move the UAE knowledge out of `Arithmetic.java` into
   the rule pack and measure on a European exam.
2. A second reader that fails differently from the first (another model, or no model for
   structured documents).
3. Memory that is re-proved when the rule set changes.
4. The strong plain agent on the other 124 final cases. The first 124 cost $0.64, so the same
   again would still fit under the 5 dollar limit. I held it back because it is the largest
   single run.
5. Real rejections from a real company. That would teach more than more synthetic cases.

## How I work in this repository

Each piece goes on its own branch and is merged through a pull request once the build and tests
pass. Small commits, one per logical change. Results are published with
`exam/tools/publish.py`, which strips machine paths; run folders under `exam/runs/` are not
committed.

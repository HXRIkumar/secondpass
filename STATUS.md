# Status

Last updated: 24 December 2026.

This file says where the project stands, so that work can be picked up from it alone. Every number here comes from a file in `results/` or from a test in this repository.

## What SecondPass is

A finance agent that corrects rejected e-invoices and cannot invent a fact. Every change it makes carries a proof that a separate checker re-checks by itself. What cannot be proven becomes a question for a person. The first country is the UAE (PINT AE). The companies and documents used for testing are made up; the rules are the official ones.

## Rules I do not break

- Rule files and official examples are downloaded by `scripts/fetch-rules.sh` and never committed. Their publisher does not allow redistribution.
- The API key stays in `.env`. It is never printed, logged or committed.
- Paid model use stays under 5 US dollars in total. The ledger in `var/spend/ledger.tsv` enforces a cap of 4.80.
- No number appears in any document unless a results file in this repository holds it.

## What is built and merged

| Part | Where | State |
|---|---|---|
| Official rules in code (Saxon, UBL schema gate, about 1 ms per invoice) | `src/main/java/dev/secondpass/rules` | works, 31 of 31 official 1.0.5 examples pass |
| Rule-change radar (behaviour differences between two rule versions) | `radar/` | works for PINT AE 1.0.4 to 1.0.5, result in `results/radar-pint-ae-1.0.4-to-1.0.5.json` |
| Company data: records, documents, field mapping, trust order | `tenant/` | works |
| Proofs and the checker that rebuilds the invoice itself | `proof/` | works, 13 tests |
| Model gateway with spend ledger, hard cap, retries, circuit breaker, reply cache | `llm/` | works, checked with real calls |
| Search for provable corrections without a model | `agent/Kernel.java` | works for record values, other readings of the same record, rule constants |
| Agent loop, plain baseline, ablation arms, per-step trace, `case` command | `agent/`, `cli/Main.java` | works on hand-made cases, 5 tests |

## In progress on other branches

- Hidden exam: made-up companies, rejected invoices with true answers kept apart from the agent, scorer and runner (`exam/`).
- Event store per company with a hash chain, outbox with idempotency keys, kill -9 and 10,000-invoice load tests (`store/`, `send/`).
- Second country: Peppol BIS Billing 3.0.22 to 3.1.0 through the same core.
- Batch root cause: one source mistake behind many failures, with a replay that proves the fix (`sourcefix/`).

## Not started

- Decision memory (a confirmed fact is not asked twice; a proof recipe that worked is replayed without a model).
- Arithmetic repair without a model.
- The screen, and the one-command start.
- Runs on the exam: tuning set first, final set once at a recorded commit.
- Attack and review round: instructions hidden in supplier emails, one company's data reaching another, model provider down.
- `MORNING.md`, `IDEAS.md`, `EXPLAIN.md`, README.

## Measured so far

- Swapping a value for another well-formed one: 15,330 swaps over the official examples, 6,726 accepted by the official rules (43.9%). File: `results/evidence-a-swap-1.0.5.json`.
- PINT AE 1.0.4 to 1.0.5: 302 rules became 308; 8 added, 2 removed, 62 changed in logic; 5 of 30 official 1.0.4 examples fail under 1.0.5. File: `results/radar-pint-ae-1.0.4-to-1.0.5.json`.
- Paid model spend to date: under 0.01 US dollars (`var/spend/ledger.tsv`, not committed).

No agent-versus-baseline number exists yet. The hand-made cases are for development only and prove nothing about quality.

## How to run what exists

```bash
scripts/fetch-rules.sh
mvn -q package
export SECONDPASS_HOME=$PWD
java -jar target/secondpass-0.1.0.jar validate pint-ae 1.0.5 <invoice.xml>
java -jar target/secondpass-0.1.0.jar radar pint-ae 1.0.4 1.0.5 results/radar.json
java -jar target/secondpass-0.1.0.jar case --case <dir> --tenant <dir> --out <dir> --arm full
```

Arms: `nothing`, `kernel`, `plain`, `plain-hints`, `full`, `full-noreader`, `full-noselect`, `full-nomemory`, `full-nokernel`.

## How I work in this repository

Each piece goes on its own branch and is merged through a pull request once the build and tests pass. Small commits, one per logical change.

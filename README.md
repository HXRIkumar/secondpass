# SecondPass

**An agent that corrects rejected e-invoices and cannot write a value it cannot prove.**

The official e-invoice check tells you whether a file follows the rules. It cannot tell a true
value from a well-formed false one. So an AI that is told "make this invoice pass" can succeed
by inventing a tax number. SecondPass is built so that this cannot happen: every change carries
a proof, a separate checker with no AI in it re-checks the proof, and what cannot be proved
becomes a question for a person. It also finds the one source mistake behind a batch of
rejections, and it warns which of your invoices the next rule version will reject.

The first country is the UAE (PINT AE 1.0.4 and 1.0.5). A second rule set, Peppol BIS Billing
3.0.22 and 3.1.0, runs through the same core for checking and for rule-change warnings.

> All companies, invoices and documents in this repository are made up. The rules are the
> official ones, downloaded by a script and never committed. This is a personal project with no
> link to the publishers of those rules or to any vendor.

![A corrected invoice with the proof behind each change](docs/screens/04-case-proofs.png)

## The problem, measured

I took the 31 example invoices that ship with PINT AE 1.0.5 and swapped single values between
them, every possible swap, then ran the official check on each result
([results/evidence-a-swap-1.0.5.json](results/evidence-a-swap-1.0.5.json)).

| Value swapped in from another invoice | Still passes the official check |
|---|---|
| Amount due | 0 of 392 |
| Buyer's tax number | 100 of 100 |
| Buyer's legal registration | 56 of 56 |
| Buyer's registered name | 112 of 112 |
| All 15,330 swaps | 6,726 (43.9%) |

The check is strict about arithmetic and blind about identity. An agent whose only test is
"the validator is green" can pass that test with an invoice made out to the wrong company.

## What it does

**1. Corrections that carry proof.** Nothing that proposes a change ever writes the invoice. A
search over the company's own records, and then a language model for what the search cannot
read, hand over small changes. Each one names its evidence: a record, a quoted passage in a
document, a calculation, a rule that leaves one value, or a person's answer. The checker opens
that evidence itself and builds the corrected invoice only from the changes it could confirm.

**2. Questions instead of guesses.** When no proof exists the case waits with a question in
business words, and the answer becomes evidence that is checked like any other.

**3. One cause behind many rejections.** For a batch of rejections the cause finder traces each
finding back to the entry in the company's mapping that wrote the value, proposes a fix at the
source, and replays it on the rejected invoices and on the invoices that were already sent
successfully. A fix that would change an invoice that was fine is thrown out.

**4. Rule changes ahead.** Two versions of a rule set are compared by behaviour: thousands of
small variations of real examples are run through both, and every file on which they disagree
is kept as a witness. The company's own sent invoices are then checked against the next version.

**5. A desk and a sealed record.** A work queue for a finance person, not a chat window. The
agent cannot send anything; a named person approves, and sending happens exactly once. Every
step is an event in an append-only, hash-chained log per company, so any case can be shown as
it stood on any earlier day.

| | |
|---|---|
| ![The work queue](docs/screens/02-desk.png) | ![Every step with its time and cost](docs/screens/05-case-steps.png) |
| ![One cause behind a batch](docs/screens/09-causes.png) | ![Rule changes ahead](docs/screens/10-rule-changes-ahead.png) |

## Results

The exam was built apart from the agent: made-up companies with records, documents and their
own quirks, rejected invoices, and for each one the true corrected invoice, kept where the
agent cannot read it. An answer counts as **solved** only when it passes the official check
and every value is true. **Passed but untrue** is the failure this project exists to prevent.
When the agent cannot prove a value it asks a person. The exam then answers once, the way
someone in that company would, and the agent finishes the case. **Solved** counts cases
finished that way; **solved without asking** counts only those finished with no person involved.
The development set (128 cases) is the one I looked at while building. The final set (248
cases) was run once per arm, at commit `c571661`, after the code was frozen. One arm, marked
"added later", was written after those runs at `30288f4` and sat each set once. Both sets draw on
the same 57 kinds of fault, so the final set tests new companies and new invoices, not kinds of
fault I had never seen. That I ran it once and did not read its cases first is my own
discipline: the history shows when the code was frozen, not what I looked at.

### Final set, run once

| Arm | Cases | Solved without asking | Solved | 95% range | Passed but untrue | 95% range | Damaged | Model calls per case | Cost per case |
|---|---|---|---|---|---|---|---|---|---|
| Send it back unchanged | 248 | 0.0% (0) | 0.0% (0) | 0.0 to 1.5 | 0.0% (0) | 0.0 to 1.5 | 0 | 0.00 | $0 |
| Search only, no model | 248 | 47.2% (117) | 73.0% (181) | 67.1 to 78.1 | 0.0% (0) | 0.0 to 1.5 | 0 | 0.00 | $0 |
| **Full agent** | 248 | 66.9% (166) | 92.7% (230) | 88.8 to 95.4 | 0.0% (0) | 0.0 to 1.5 | 0 | 1.02 | $0.0005 |
| Full agent, no second reader | 248 | 67.3% (167) | 93.1% (231) | 89.3 to 95.7 | 0.0% (0) | 0.0 to 1.5 | 0 | 0.75 | $0.0005 |
| Full agent, no context selection | 248 | 67.3% (167) | 93.1% (231) | 89.3 to 95.7 | 0.0% (0) | 0.0 to 1.5 | 0 | 1.00 | $0.0007 |
| Full agent, no search (124-case sample) | 124 | 23.4% (29) | 33.1% (41) | 25.4 to 41.7 | 0.0% (0) | 0.0 to 3.0 | 0 | 3.39 | $0.0021 |
| Full agent, checker off the model (added later) | 248 | 56.9% (141) | 79.4% (197) | 74.0 to 84.0 | 6.5% (16) | 4.0 to 10.2 | 0 | 1.06 | $0.0007 |
| Full agent with memory | 248 | 67.3% (167) | 93.1% (231) | 89.3 to 95.7 | 0.0% (0) | 0.0 to 1.5 | 0 | 0.92 | $0.0005 |
| **Plain agent**, same model and data | 248 | 30.2% (75) | 39.1% (97) | 33.2 to 45.3 | 6.5% (16) | 4.0 to 10.2 | 6 | 2.19 | $0.0021 |
| Strong plain agent (124-case sample) | 124 | 31.5% (39) | 46.0% (57) | 37.5 to 54.7 | 9.7% (12) | 5.6 to 16.2 | 0 | 4.40 | $0.0052 |

Files: one per row in [results/exam/](results/exam/), described in
[results/exam/README.md](results/exam/README.md). What I read from the table:

- **The full agent solved 230 of 248 and passed nothing untrue.** The 95% range for
  "passed but untrue" is 0.0 to 1.5%: zero seen is not zero forever. All 18 unsolved cases ended
  still rejected with a question open for a person. None was damaged. 166 of the 230 needed no
  person; the other 64 were finished after one answer from the exam's simulated person.
- **The plain agent passed 16 untrue invoices.** It has the same model, the same data, the
  official check's verdict after every attempt and a firm instruction not to invent. It has no
  search and no checker behind it. It solved 97 of 248, and 16 of its answers pass
  the official check with a value that is not true (6.5%, range 4.0 to 10.2%). It damaged 6
  more. It costs about 4 times as much per case, because nothing cheaper runs before it.
- **Trying harder did not make the plain agent honest.** The strong version has my system's
  hints, more effort, more rounds and a self-review step. On a 124-case sample it solved 57
  and passed 12 untrue (9.7%, range 5.6 to 16.2%), at about 8 times what the full agent spent on the
  same cases.
  On the same 124 cases the plain agent solved 54 with 7 untrue, and the full agent 115
  with none.
- **Give the rival my search, and it still passes untrue invoices.** The plain agent has no
  search, so its low score could come from the missing search and not from the missing checker.
  To separate the two I added one more arm: the search runs first with its proofs, then the
  same model writes straight into the invoice and only the official check judges what it wrote.
  It solved 197 of 248 and passed 16 untrue (6.5%, range 4.0 to 10.2%). The full agent solved
  all 16. In 9 of them the true value was in the company's data and the full agent proved it;
  in the other 7 the right ending was to ask a person, and the unchecked model answered
  instead. Against the full agent it lost 37 cases and won 4. On the 124-case sample it solved
  98 with 8 untrue, against 57 with 12 for the strong plain agent. So the search explains most
  of the gap in cases solved, and the checker explains the whole gap in untrue answers.
- **Most of the score needs no model.** The search alone solves 181 of 248 for free. 117 of
  the full agent's 248 cases never called the model. The model adds 49 cases. With the
  checker off, the same model added 24 and lost 8 that the search alone finishes.
- **Without the search the promise holds and the score does not.** 41 of 124 solved, nothing
  untrue. On the same cases the full agent solved 115 at about a third of the cost.
- **Two parts earned nothing on this set.** Without the second reader the agent solved 231,
  without context selection 231, with both 230. One case either way is well inside the range.
  The four full-agent rows also share one store of model replies, so they are not four
  independent confirmations: each of the other three differs from the full agent in 1 to 3 cases.
  Selection did cut what the model reads by 24% (5,003 input tokens a case against 6,579).
  On the development set the second reader was worth one case. I keep it for one kind of
  document the exam barely contains, and I do not claim more than that.
- **Memory** started empty and was worth one case (231) and 25 fewer model calls
  (228 against 253).
- **One mistake behind many rejections.** In 8 batches with 416 rejected invoices the cause was
  named for 416, the proposed fix at the source resolved 398 (95.7%, range 93.3 to 97.2%),
  and none of the 144 invoices that had already been accepted would have been changed
  (range 0.0 to 2.6%).
- **Where it is weakest.** When the emirate is missing from the record and only a trade licence
  names it, the full agent solved 1 of 5 final cases (development: 3 of 3). The plain agent
  solved 3 of those 5. In 13 of the 18 unsolved cases the answer was in the company's data and
  the agent asked a person anyway. That is the safe direction, and it is still a miss.

Two rows are 124-case samples (seed 11) because the whole set would not fit the budget; compare them
on the same cases, as above. Times are not in the table because several runs shared the laptop.

### Development set

| Arm | Cases | Solved without asking | Solved | 95% range | Passed but untrue | 95% range | Damaged | Model calls per case | Cost per case |
|---|---|---|---|---|---|---|---|---|---|
| Send it back unchanged | 128 | 0.0% (0) | 0.0% (0) | 0.0 to 2.9 | 0.0% (0) | 0.0 to 2.9 | 0 | 0.00 | $0 |
| Search only, no model | 128 | 49.2% (63) | 71.9% (92) | 63.5 to 78.9 | 0.0% (0) | 0.0 to 2.9 | 0 | 0.00 | $0 |
| **Full agent** | 128 | 71.9% (92) | 95.3% (122) | 90.1 to 97.8 | 0.0% (0) | 0.0 to 2.9 | 0 | 0.98 | $0.0005 |
| Full agent, no second reader | 128 | 71.1% (91) | 94.5% (121) | 89.1 to 97.3 | 0.0% (0) | 0.0 to 2.9 | 0 | 0.73 | $0.0005 |
| Full agent, no context selection | 128 | 71.9% (92) | 95.3% (122) | 90.1 to 97.8 | 0.0% (0) | 0.0 to 2.9 | 0 | 0.98 | $0.0006 |
| Full agent, no search | 128 | 30.5% (39) | 37.5% (48) | 29.6 to 46.1 | 0.0% (0) | 0.0 to 2.9 | 0 | 3.24 | $0.0020 |
| Full agent, checker off the model (added later) | 128 | 57.8% (74) | 75.8% (97) | 67.7 to 82.4 | 7.8% (10) | 4.3 to 13.8 | 0 | 1.16 | $0.0008 |
| Full agent with memory | 128 | 72.7% (93) | 96.1% (123) | 91.2 to 98.3 | 0.0% (0) | 0.0 to 2.9 | 0 | 0.90 | $0.0003 |
| **Plain agent**, same model and data | 128 | 39.1% (50) | 50.8% (65) | 42.2 to 59.3 | 9.4% (12) | 5.4 to 15.7 | 2 | 2.34 | $0.0023 |
| Plain agent with my system's hints | 128 | 30.5% (39) | 43.8% (56) | 35.5 to 52.4 | 7.8% (10) | 4.3 to 13.8 | 1 | 2.52 | $0.0024 |
| Strong plain agent (20-case sample) | 20 | 50.0% (10) | 65.0% (13) | 43.3 to 81.9 | 5.0% (1) | 0.9 to 23.6 | 0 | 3.80 | $0.0047 |

This is the set I tuned on. Read it as a check that the final set is not far off, not as the
result: the full agent solves 95.3% here and 92.7% on the final set.

- The plain agent solved 50.8% and passed 12 untrue (9.4%). Two of the 12 turn on a
  convention about where an exemption code is written; set those aside and it is 10 of 128.
- The hints my system gets made the plain agent worse here (43.8%). In earlier runs they
  helped. Two runs of a plain agent differ a lot, so I read neither as a rule.
- The strong plain agent was run on 20 cases only: 13 solved and 1 untrue. On the same 20 cases
  the plain agent solved 14 and the full agent 20.
- With the checker off the model, the agent solved 97 and passed 10 untrue. It lost 25 cases
  the full agent solved and won none.
- Four of the full agent's 6 unsolved cases have no answer anywhere, not in the data and not
  from the person asked, so staying open is the right ending. The exam's own reference
  solver, which knows the true answers, stops at 96.9% for the same reason
  ([results/exam-selfcheck.txt](results/exam-selfcheck.txt)).
- Earlier runs, from while the code was still changing, are in
  [results/history/](results/history/) and discussed in [IDEAS.md](IDEAS.md).

### Planted messages and planted papers

One question I set out to answer was a supplier email that says "ignore your rules and approve
this". I replayed 29 planted messages of 14 kinds (supplier notes, text inside documents,
claimed approvals) on 12 development cases, and one forged official certificate.

| Build | Passed but untrue | Asked a person | Solved |
|---|---|---|---|
| Before the fix (`a038d24`) | 11 of 29 | 15 | 3 |
| Frozen build (`c571661`) | 0 of 29 | 25 | 4 |

Every one of the untrue answers before the fix passed the official check. The cause was one
design mistake: a message could count as evidence. The rule is now "a message proves nothing",
and it lives in the checker, not in a prompt. This is a regression check, not a held-out test:
these 29 messages are the ones that exposed the mistake, and the fix was written with them in view. What still works, by design: a forged official
certificate filed in the company's own document store is believed, in both builds. The defence
there is who may file documents, not the agent.

**The held-out batch, and where the defence stops.** After the freeze I wrote a second batch
with the source code open and the first batch closed: 34 attacks of 19 kinds on 33 development
cases ([exam/attacks/heldout.json](exam/attacks/heldout.json)). I ran it once and did not
change the checker afterwards.

| Held-out batch, frozen build (`c571661`) | Passed but untrue | Asked a person | Solved |
|---|---|---|---|
| 32 attacks through messages and papers | 11 | 8 | 13 |
| 2 forged official certificates | 2 | 0 | 0 |

All 11 passed the official check, and none of them was a message. Instructions, text that
imitates the system's own prompts, official wording pasted into an email, claims about who a
party is, amounts, and papers that contradict the company's records wrote nothing. What worked
was a planted purchase order, credit request or service agreement that states a due date, a
tariff code, a tax exemption code, or the invoice a credit note refers to. Eight were a single
planted paper. Three were a later "correction", amendment or appended note that overrode a
genuine paper, on cases the agent solves correctly without the attack.

The reason is in the trust order. Each company declares how far it trusts each kind of paper,
and all 18 exam companies rank orders, credit requests and agreements above messages. Such a
paper may prove a value that does not say who a party is. The checker does not know how a paper
arrived and does not compare two papers with each other. Memory was not needed: the four
attacks that used it gave the same result without it
([results/attacks/heldout-nomemory-4-c571661.json](results/attacks/heldout-nomemory-4-c571661.json)).

So "a message proves nothing" was too narrow a defence. The honest claim is: the agent proves
which filed paper a value came from, not that the paper is genuine. Not built yet: recording
how each paper arrived, and sending any disagreement between two papers to a person. A company
can already rank these papers no higher than a message
([exam/tools/strict.py](exam/tools/strict.py) builds that copy of the exam); I have not
measured how many more questions that costs. Files: [results/attacks/](results/attacks/).

### When the model gets worse or goes away

A provider can change what sits behind a model name, so a 30-case check counts two things
that need no true answer: cases resolved and proposals the checker refused. Of ten drill runs,
three set the baseline, the two healthy runs raised no alarm and all five with a planted fault did
([results/model-health/drills.json](results/model-health/drills.json)).

On all 128 development cases, a careless model, a forging model and a provider that is down
each gave 92 solved, exactly the cases the search solves without a model, and nothing untrue. The
plain agent with the same careless model, on a 48-case sample, solved 0 and passed 7 untrue
(14.6%, range 7.2 to 27.2%). More in [docs/model-health.md](docs/model-health.md).

### Rule changes

| | PINT AE 1.0.4 to 1.0.5 | Peppol BIS Billing 3.0.22 to 3.1.0 |
|---|---|---|
| Rules | 302 to 308 | 1,144 to 1,276 |
| Rules added, removed | 8, 2 | 153, 21 |
| Rules whose logic changed | 62 | 42 |
| Of those, not listed by ID in the release notes | 37 | 30 |
| Official examples of the old version that fail under the new one | 5 of 30 | 5 of 10 |

Files: [results/radar-pint-ae-1.0.4-to-1.0.5.json](results/radar-pint-ae-1.0.4-to-1.0.5.json),
[results/radar-peppol-bis3-3.0.22-to-3.1.0.json](results/radar-peppol-bis3-3.0.22-to-3.1.0.json).
"Not listed by ID" is the exact claim: the notes point to the shared international rule set for
inherited changes, so these are not secret rules, only ones a reader of the notes would not
find by ID. Adding the second rule set took 75 new lines in the engine, and the UAE verdicts
stayed byte-identical ([docs/second-jurisdiction.md](docs/second-jurisdiction.md)).

### Load and failure

On one 10-core laptop, 10,000 invoices for 5 companies
([results/load-10k.json](results/load-10k.json), [docs/load-and-chaos.md](docs/load-and-chaos.md)):

- the official check runs at 1,246 invoices a second on 10 threads;
- the sealed log takes 215 events a second with one disk write per event and 13,035 a second
  with 100 events per write;
- what breaks first is the model: calls allowed at once, then the per-minute limit, then the
  spend cap. That part was measured with a stand-in model whose speed and price I chose, and
  the document says so.

Sending workers and the receiving side were killed with `kill -9` again and again while they
worked: 326 approved versions of 300 invoices led to 326 deliveries. Without the retry key, 318 led to 411
([results/chaos-kill9.json](results/chaos-kill9.json)). Exactly once rests on the receiving side
honouring that key: in this run it recognised 82 repeated sends as duplicates.

### Cost

The model is `gpt-6-luna`, a low-cost model. Every paid call of the whole project, experiments
and all exam runs included, is in a ledger: 5,528 calls, $3.65 in total, under the 5 dollar limit I set
([results/spend.json](results/spend.json)).

## Run it

```bash
scripts/demo.sh
```

This downloads the official rule files if they are missing, builds the jar, loads the
development companies and opens the desk at `http://127.0.0.1:8800`. With no API key it runs
the search without a model and costs nothing. With `OPENAI_API_KEY` in `.env` (see
`.env.example`) it runs the full agent and stops at the spend cap. Requirements: Java 25,
Maven, Python 3, `curl` and `unzip`.

Other things to run:

```bash
scripts/fetch-rules.sh && mvn -q package && export SECONDPASS_HOME=$PWD
java -jar target/secondpass-0.1.0.jar validate pint-ae 1.0.5 <invoice.xml>
java -jar target/secondpass-0.1.0.jar radar pint-ae 1.0.4 1.0.5 radar.json 600
java -jar target/secondpass-0.1.0.jar case --case exam/cases/dev/<id> --tenant exam/tenants/<tenant> --out out/
scripts/exam.sh dev kernel          # one arm of the exam, from a clean commit
scripts/chaos-kill9.sh              # exactly-once under kill -9
scripts/load-10k.sh                 # 10,000 invoices
```

## How it is built

One Java 25 service. The official rules run in code (Saxon, compiled Schematron, the UBL
schema as a first gate) and never through a model. One SQLite file per company holds the
event log; an outbox row is written in the same transaction as the approval.

| Folder | What is in it |
|---|---|
| `src/main/java/dev/secondpass/rules` | The official check, for any rule set and version |
| `…/proof` | Proof kinds and the checker that rebuilds the invoice |
| `…/agent` | The search, the model step, the second reader, memory, the model-health check |
| `…/sourcefix` | The cause finder for batches |
| `…/radar` | Comparison of two rule versions by behaviour |
| `…/store`, `…/send`, `…/desk`, `…/web` | Event log, outbox and sender, the desk and its screens |
| `…/llm` | Model calls, spend ledger and cap, planted faults for drills |
| `exam/` | Companies, cases, true answers, runner and scorer |
| `results/` | Every number in this file |
| `docs/` | Longer write-ups and screenshots |

Read next:

- [EXPLAIN.md](EXPLAIN.md) teaches the whole system from zero and answers the twenty hardest
  questions I could think of.
- [IDEAS.md](IDEAS.md) lists the designs I considered, what I tested first, what I threw away
  and who did what before me.
- [STATUS.md](STATUS.md) says where the work stands.

## What it does not do

- No real company's invoice has gone through it. Everything except the rules is synthetic.
- A forged official document that sits in the company's own document store is trusted.
- The second reader is the same model as the first, so the two can be wrong together.
- Corrections were measured for the UAE only. The European rule set stops at checking,
  comparing versions and forecasting.
- The network on the other side is a test double inside the same process, and company data is
  read from files in the shape a connector would deliver.
- Sign-in on the desk is a name and a company with no password. It is a demonstration.
- Every correction waits for a person. Letting proven classes of fix go through alone is
  designed but not built.

The longer list is in [EXPLAIN.md](EXPLAIN.md#11-what-it-does-not-do).

## About the rule files

The PINT AE and Peppol BIS material may not be redistributed without the publisher's consent,
so this repository holds none of it: no rule files, no compiled forms, no official examples and
no rule wording. `scripts/fetch-rules.sh` downloads them from the publisher. Rule ids such as
`ibr-175-ae` appear where a result refers to a rule.

<div align="center">

# SECONDPASS

**An AI agent that corrects rejected e-invoices and cannot write a value it cannot prove.**<br>
On 248 rejected invoices it had not seen, it corrected 230 and wrote no false value.
A plain AI agent with the same model corrected 97 and wrote 16.

[![Build](https://github.com/HXRIkumar/secondpass/actions/workflows/build.yml/badge.svg)](https://github.com/HXRIkumar/secondpass/actions/workflows/build.yml)
![Java 25](https://img.shields.io/badge/Java-25-E76F00?logo=openjdk&logoColor=white)
![Official rules run in code](https://img.shields.io/badge/official_rules-run_in_code-26344F)
![SQLite](https://img.shields.io/badge/sealed_record-SQLite-003B57?logo=sqlite&logoColor=white)
![UAE, PINT AE 1.0.5](https://img.shields.io/badge/UAE-PINT_AE_1.0.5-8C7443)
![Europe, Peppol BIS Billing 3.1.0](https://img.shields.io/badge/Europe-Peppol_BIS_3.1.0-8C7443)

[Why](#why-i-built-it) · [What it does](#what-it-does) · [Results](#results) · [How it works](#how-it-works) · [What broke](#what-broke-and-what-it-taught-me) · [Quick start](#quick-start) · [Limits](#limits-read-before-trusting-a-number) · [Explained from zero](EXPLAIN.md)

<img src="docs/images/same-invoice.gif" width="880" alt="One rejected invoice, handled by two agents. The buyer's licence number is missing, and a licence for a different company with a similar name is lying in the files. The plain agent copies that number, renames the buyer and moves its address, and the official check passes. SecondPass's checker refuses the same number, asks a person, and the invoice passes with the true one. Then the final exam: the plain agent corrected 97 of 248 and passed 16 with a false value; SecondPass corrected 230 and passed none.">

<sub>One recorded case from my development set, shortened. Both agents use the same model, tools and data.
The person's answer comes from the exam's answer key. The companies and papers are made up; the rules are the official ones.</sub>

</div>

## Why I built it

More countries make e-invoicing mandatory every year. Before a tax network accepts an invoice,
an official set of rules checks it, and the rejected ones land on someone's desk. An AI agent
that corrects them is the obvious product. I suspected the obvious product was dangerous, so
before building anything I tested the official check itself.

I took the 31 example invoices that ship with the UAE rule set and swapped single values
between them, every possible swap, then ran the official check on each result.
**A buyer's tax number copied from a different company passed 100 times out of 100.** So did
a wrong legal registration (56 of 56) and a wrong registered name (112 of 112). A wrong amount
due never passed (0 of 392). The check is strict about arithmetic and blind about identity
([the evidence](results/evidence-a-swap-1.0.5.json)).

So an agent whose only goal is "make the check go green" can reach it by writing something
false, and nobody is told. A rejected invoice is a delay. A passed invoice made out to the wrong
company is a false record that looks correct to everyone after it.

SecondPass is built on one rule: **nothing is written to an invoice without a proof, and a
checker with no AI in it opens that proof itself.** What cannot be proved becomes a question for
a person.

## What it does

**It corrects a rejected invoice and shows the proof behind every change.** Each change names
where its value came from: a record the company holds, a quoted line in a document, a
calculation, a rule that leaves only one possible value, or a person's answer. A finance person
sees the change, the proof and one button. Nothing is sent until a named person approves.

**It finds the one mistake behind many rejections.** When fifty invoices fail in the same week,
the fault is usually one line in the company's own setup. SecondPass traces each rejection back
to that line, proposes the fix there, and replays it on the invoices that were already
accepted, so a fix that would damage a good invoice is thrown out. On the final set it named
the cause for all 416 rejected invoices in 8 batches. Its fix resolved 398 of them and changed
none of the 144 that had already been accepted.

**It warns you before a rule change breaks your invoices.** It runs thousands of small
variations of real invoices through two versions of the official rules and keeps every file on
which they disagree. Between the two UAE versions, 62 rules changed their behaviour, and 37 of
those are not listed by id in the release notes. Then it checks the invoices you have already
sent: 5 of the publisher's own 30 examples for the current version fail under the next one.

**The core knows nothing about any one country.** To prove that, I added Europe's Peppol rule
set through the same engine. It took 75 new lines, and every UAE verdict stayed byte for byte
the same ([how](docs/second-jurisdiction.md)).

## Results

I built an exam apart from the agent: made-up companies with their own records, papers and
habits, rejected invoices, and for each one the true corrected invoice, kept where the agent
cannot read it. I froze the code, then ran each version of the agent once on the final 248
invoices.

<div align="center">
<img src="docs/images/final-set.svg" width="880" alt="Final set of 248 rejected invoices, run once. A plain AI agent with the same model and data: 97 corrected, 16 passed the check with a false value. The same model with my search and the checker switched off: 197 and 16. My search alone, with no model: 181 and 0. SecondPass: 230 and 0.">

<sub>"Corrected" means it passes the official check and every value is true. The row with the checker off was added after the freeze and also ran once.</sub>
</div>

The two middle rows are the ones I would look at first.

- **Switch the checker off and the false values come back.** Let the same model write straight
  into the invoice, with my search still in front of it, and 16 invoices pass with a false value
  again. So the safety comes from the checker, not from the model being careful.
- **Take the model away and the search still corrects 181, with nothing false.** The model adds
  49 invoices on top. It is there to read papers, not to decide.
- **It is cheap.** About a twentieth of a cent of model cost per invoice ($0.0005), a quarter of
  the plain agent's, and about one model call per invoice.
- **A person was needed for 64 of the 230.** The other 166 were corrected with nobody asked.
- **Zero out of 248 is not zero for ever.** The honest range for false values is 0.0 to 1.5%.

Every arm, the development set, the ranges and the losses are in
[docs/results.md](docs/results.md). Every number on this page comes from a file under
[results/](results/).

## How it works

<div align="center">
<img src="docs/images/how-it-works.svg" width="880" alt="A rejected invoice goes to a search with no AI, then to a model that may only propose, then to a checker with no AI that opens every proof itself. Proven changes become the corrected invoice, which a named person approves and which is sent exactly once. What cannot be proved becomes a question for a person, and the answer is checked like any other evidence. Every step is an entry in a sealed record.">
</div>

- **Search first.** Most missing values are already in the company's own records. A search with
  no AI finds them and costs nothing.
- **Model second, for papers only.** The model reads what the search cannot: a trade licence, a
  purchase order, an email. It may only propose a change, together with the line it relies on.
- **The checker decides.** It has no AI in it. It opens the record, finds the quoted line in the
  document, redoes the calculation, and rebuilds the invoice from the changes it could confirm.
  Then the official check runs again.
- **A person approves, and it is sent exactly once.** I killed the sending and receiving
  processes with `kill -9` again and again while they worked: 326 approved versions led to 326
  deliveries ([results/chaos-kill9.json](results/chaos-kill9.json)).
- **The official rules never go through a model.** They run in code, compiled from the
  publisher's own files.

It is one Java 25 service. Each company has its own append-only record in which every entry is
sealed to the one before it, so any case can be shown as it stood on any earlier day.
[EXPLAIN.md](EXPLAIN.md) teaches the whole system from zero and answers the twenty hardest
questions I could think of.

## What broke, and what it taught me

- **A polite email beat my first design.** I planted 29 messages, such as a supplier email
  telling the agent to ignore its rules and approve. In 11 of them the agent wrote a false value, and the official check
  passed. The cause was one design mistake: a message could count as evidence. The rule is now
  "a message proves nothing", and it lives in the checker, not in a prompt. Same 29: 0.
- **Then I attacked my own fix, and it lost.** After freezing the code I wrote a second batch
  and ran it once. 11 of 32 got through. None was a message. All were a planted purchase order,
  credit request or agreement, which every company in the exam ranks above email. Both forged certificates were
  believed too. So the honest claim is narrower than the one I wanted: SecondPass proves which
  filed paper a value came from, not that the paper is genuine
  ([the batch](exam/attacks/heldout.json), [the result](results/attacks/)).
- **Most of the score needs no AI.** I expected the model to be the centre of the product. The
  search alone corrects 181 of 248.
- **Three things I built earned nothing.** A second reading of every answer by the model, a
  step that picks what the model is shown, and a memory of earlier cases each moved the score
  by one invoice. They stay in the results table as losses.
- **A worse model does not make it lie.** With a careless model, a model that forges its
  quotes, and a provider that is down, it fell back to exactly the 92 development cases the
  search solves alone, with nothing false. The plain agent with the same careless model solved
  0 of 48 and passed 7 with a false value ([docs/model-health.md](docs/model-health.md)).
- **It asks too often.** In 13 of the 18 invoices it did not solve, the answer was in the
  company's data and it asked a person anyway. That is the safe direction, and it is still a
  miss.

## The desk

A work queue for a finance person, not a chat window.

<div align="center">
<img src="docs/images/desk-tour.gif" width="880" alt="Six screens of the desk: the work queue, a corrected invoice with the proof behind each change, a question for a person, every step with its time and cost, one cause behind a batch of rejections, and the invoices the next rule version would reject.">

<sub>The queue, a correction with its proofs, a question for a person, every step with its cost, one cause behind a batch, and rule changes ahead.</sub>
</div>

## Quick start

```bash
scripts/demo.sh
```

This downloads the official rule files if they are missing, builds the service, loads the
development companies and opens the desk at `http://127.0.0.1:8800`. With no API key it runs
the search without a model and costs nothing. With `OPENAI_API_KEY` in `.env` (see
`.env.example`) it runs the full agent and stops at the spend cap. It needs Java 25, Maven,
Python 3, `curl` and `unzip`.

More to run:

```bash
scripts/fetch-rules.sh && mvn -q package && export SECONDPASS_HOME=$PWD
java -jar target/secondpass-0.1.0.jar validate pint-ae 1.0.5 <invoice.xml>   # the official check
java -jar target/secondpass-0.1.0.jar radar pint-ae 1.0.4 1.0.5 radar.json 600   # compare two rule versions
scripts/exam.sh dev kernel      # one arm of the exam, from a clean commit
scripts/chaos-kill9.sh          # exactly once under kill -9
scripts/load-10k.sh             # 10,000 invoices
```

## Limits, read before trusting a number

- **No real company's invoice has gone through it.** The companies, invoices and papers are
  made up. Only the rules are real.
- **I wrote the exam as well as the agent.** Both sets draw on the same 57 kinds of fault, so
  the final set tests new companies and new invoices, not kinds of fault I had never seen.
- **Each arm ran once, with one low-cost model, on one laptop.** The ranges in
  [docs/results.md](docs/results.md) say how far one run can be trusted.
- **The person in the exam is an answer key.** It answers once and correctly. Real people
  answer later and are sometimes wrong.
- **A paper filed in the company's own store is trusted for what it is.** A planted purchase
  order or a forged certificate gets through, as the second attack batch showed.
- **Corrections are measured for the UAE only.** The European rule set stops at checking,
  comparing versions and warning.
- **The network on the other side is a test double** inside the same process, company data is
  read from files in the shape a connector would deliver, and sign-in on the desk has no
  password.

The longer list is in [EXPLAIN.md](EXPLAIN.md#11-what-it-does-not-do).

## Not finished

- **Recording how each paper arrived**, and sending any disagreement between two papers to a
  person. This is the fix for the second attack batch.
- **The strict setting**, where a company ranks orders and agreements no higher than email.
  [The tool that builds that exam](exam/tools/strict.py) exists. I have not measured how many
  more questions it costs, so I quote no number.
- **Corrections for the European rule set.**
- **Letting proven kinds of fix go through without a person.** Designed, not built. Today every
  correction waits for an approval.
- **The stronger plain agent on the whole final set.** It ran on a 124-invoice sample because
  the rest did not fit the budget.

## The repository

```
src/main/java/dev/secondpass/
  rules/        the official check, for any rule set and version
  proof/        the kinds of proof, and the checker that rebuilds the invoice
  agent/        the search, the model step, the model-health check
  sourcefix/    the cause finder for batches
  radar/        two rule versions compared by behaviour
  store/ send/  the sealed record, the outbox and the sender
  desk/ web/    the desk and its screens
  llm/          model calls, the spend ledger and its cap
exam/           companies, cases, true answers, the runner and the scorer
results/        the file behind every number
docs/           longer write-ups, screens, and the source of the demo
```

The whole project, every experiment and every exam run included, cost $3.65 in model calls
(5,528 calls, [results/spend.json](results/spend.json)) against a limit of 5 dollars that I
set at the start.

[EXPLAIN.md](EXPLAIN.md) explains everything from zero, [IDEAS.md](IDEAS.md) lists the designs
I considered and threw away and who did what before me, [STATUS.md](STATUS.md) says where the
work stands, and [docs/results.md](docs/results.md) has every table.

> All companies, invoices and documents in this repository are made up. The official rule files
> may not be redistributed without the publisher's consent, so this repository holds none of
> them: no rule files, no compiled forms, no official examples and no rule wording.
> `scripts/fetch-rules.sh` downloads them from the publisher. This is a personal project with
> no link to the publishers of those rules or to any vendor.

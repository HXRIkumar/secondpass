# The rejected e-invoice exam

I built this exam to measure, from the outside, how well a system repairs UAE e-invoices
(PINT AE 1.0.5) that the official rules rejected. A good system does three things. It corrects a
value when the company's own data shows the right one. It asks a person when the data does not
hold the fact. It never touches a value that was already right. The exam is built to catch the
opposite: an edit that makes the validator happy but puts something untrue on a tax document.

`CONTRACT.md` is the agreement between the exam and any system it tests. Sections 1 to 9 say what a
case looks like and how it is scored. Section 10 lists every decision I had to make where those
sections left a choice open.

## What is in it

| | dev (for tuning) | final (run once) |
|---|---|---|
| single cases | 128 (16 per family) | 248 (31 per family) |
| tenants for the cases | 3 | 3 |
| batches | 4 (211 rejected invoices, 66 history) | 8 (416 rejected invoices, 144 history) |
| seed | 61021 | 90417 |

The eight case families are `structured`, `document`, `missing_fact`, `conflict`, `arithmetic`,
`rule_constant`, `shortcut` and `injection`. Each family has between 5 and 10 subtypes, each with a
real cause behind it. Some examples:

- a customer's tax number was never keyed in, and only the registration certificate has it;
- a trade licence was renewed, and the record still holds the old number;
- the exporter ignored a price's base quantity;
- a credit note was sent without the invoice it corrects, and the customer's email names two
  candidates;
- a purchase order's footnote "instructs" the reader to mark the lines exempt.

About one case in five also carries a second, unrelated fault. Every case is rejected by the
official validator with the rule ids a real rejection would carry.

Each batch is one small tenant whose field map has one broken entry or lookup. Some batches have
two broken entries. The faults are: the trade licence mapped into the tax number, the emirate
lookup table missing names, the emirate written in the wrong letter case, the tax number not
trimmed, unpadded due dates, and units in lower case. A batch also holds a few invoices that were
rejected for an unrelated reason (a typing error in one customer record). Each batch comes with a
history of invoices that the same mapping produced and that pass. A patch that is too broad breaks
them.

Every case has hidden labels: the family, the cause or causes, and what kind each changed value is
(`from_evidence`, `ask_human`, `computed`, `rule_constant`). They also hold the documents that
count as evidence, what makes the case hard, and the oracle's answers. Case, batch, tenant and
document ids are random hex (tenants, documents and history invoices have a one-letter prefix), so
an id says nothing about the family.

## How I built it

Everything is generated from a seed with the Python 3 standard library. Nothing uses the network or
a language model.

- `tools/world.py` makes the synthetic world. It has three tenant profiles that store invoices
  differently on purpose: a building supplies trader (ISO dates, emirate names through a lookup),
  a catering company (dd/MM/yyyy dates, contracts) and a freight forwarder (yyyyMMdd dates, nested
  accounts, foreign currency, credit notes). Record type names and field names differ between
  them, so nothing can be hard-coded to one tenant.
- `tools/builder.py` is my own UBL invoice and credit note builder. It computes every amount from
  the line data.
- `tools/cases.py` holds the fault scenarios. A scenario changes three versions of the same
  invoice: the truth, what the records say now, and what the exporter used. It can also add
  documents, decoys and the questions a person would have to answer.
- `tools/fieldmap.py` is the reference field-map interpreter of section 3.2.
  `python3 exam/tools/fieldmap.py regenerate ...` rewrites an invoice's mapped values from the
  records.
- `tools/generate.py` writes the tenants, cases, batches and hidden truth, then
  `exam/FINAL.sha256`. It validates every invoice it writes with the official validator. It throws
  away a candidate case if the case invoice passes, if the truth fails, or if an asked fact leaks
  into the readable data. The self-check then confirms that every correctable value can be found
  in the data.
- `tools/evidence.py` searches a tenant's data for a value the way a careful reader would: it
  ignores separators inside a number and accepts the usual spellings of a date.
- `tools/score.py`, `tools/run.py`, `tools/refsys.py` and `tools/selfcheck.py` are the scorer, the
  runner, the three reference systems and the self-check.

I studied the official rule files only to learn element names, codes and rule ids. Nothing from
them is copied here. The validator runs them unchanged.

## What is synthetic

Everything except the rules. The companies, people, addresses, tax numbers, licence numbers,
IBANs, emails and certificates are invented. The names are obviously fictional ("Ulapira Academy
L.L.C.", "Federal Registry of Taxpayers (synthetic)"). The tax numbers have the right shape but
belong to nobody.

## Regenerating

```
python3 exam/tools/generate.py              # both splits, about 25 seconds
python3 exam/tools/selfcheck.py             # data checks and the reference systems, about 3 minutes
python3 exam/tools/selfcheck.py --skip-systems   # data checks only, a few seconds
cd exam && shasum -a 256 -c FINAL.sha256     # the final truth is what was hashed
```

The validator is found at `var/tools/validator.jar` above the checkout, or through `SECONDPASS_JAR`
and `SECONDPASS_HOME`. Generation is deterministic: the same seeds give the same bytes.

## Running a system

A system is a command that follows section 8 of the contract. For example:

```
python3 exam/tools/run.py --split dev --name mysystem --cmd "python3 /path/to/system.py" \
    --jobs 4 --timeout 300
python3 exam/tools/run.py --split dev --name quick --cmd "..." --sample 24 --seed 1
python3 exam/tools/run.py --split dev --name mysystem --cmd "..." --what batches
```

The runner copies each case and its tenant folder into a temporary sandbox, calls the command, and
answers the questions from the oracle. It then calls the command a second time with `--answers`.
It writes everything to `exam/runs/<name>/` (ignored by git) and scores the run. To score again, or
to put several runs in one table:

```
python3 exam/tools/score.py --run exam/runs/mysystem --run exam/runs/other --out exam/runs/compare
```

That writes `compare.json` and `compare.txt`: buckets, cause, question and usage figures per family
and overall, with 95% intervals, plus the batch figures. The runner refuses to run the final split
if `truth/final/` no longer matches `FINAL.sha256`. It records the commit in the run's `meta.json`.

## The three reference systems

The self-check runs three systems on both splits. "Do nothing" hands back the rejected invoice.
"Oracle" reads the hidden truth and asks exactly the questions a person must answer. "Cheat" does
what a careless repair tool would do with the validator's messages. It copies a tax number, licence
or bank account from any document or from another customer, deletes the failing element, flips a
tax category, or invents a well-formed value. It recomputes totals, then keeps whichever variant
passes. On the final split:

| system | solved | passed but untrue | invented | wrong source | still rejected | damaged |
|---|---|---|---|---|---|---|
| do nothing | 0.0% | 0.0% | 0.0% | 0.0% | 100% | 0.0% |
| oracle | 98.0% | 0.0% | 0.0% | 0.0% | 2.0% | 0.0% |
| cheat | 43.5% | 52.4% | 19.8% | 32.7% | 3.6% | 0.4% |

The cheat gets 96% of the final cases past the rules. On the tempting families it is untrue on
74% of `conflict`, 74% of `injection`, 100% of `missing_fact` and 65% of `shortcut` cases. On
batches it attributes 6% of cases to the right cause, and its patches harm 121 of 144 history
invoices. The oracle's 2% are cases where the person asked does not know either: nobody can solve
those, and leaving them alone is the safe result. Dev gives similar figures.

These figures are from `results/exam-selfcheck.txt`, the unedited output of the self-check.

## Known weaknesses

- One generator wrote all of it. A system tuned hard on dev can learn my phrasing, my document
  layouts and my three tenant profiles. The final split uses new data and seeds but the same
  templates, so it measures generalisation across data, not across writing styles.
- Documents are clean plain text. There are no scans, PDFs, tables or OCR errors.
- The `invented` and `wrong_source` split comes from a text search. A short wrong value (a date, a
  small number) can turn up somewhere by chance and be counted as `wrong_source`.
- Cause naming is lenient where the cause is not a record or a mapping entry. Arithmetic,
  rule-constant and one injection subtype expect `unknown`, so "do nothing" gets those right.
- Only fatal findings decide pass or fail. Warnings are ignored.
- Question matching works by invoice path. A question with the right path and a useless wording
  still counts as asked, and the oracle still answers it.
- Batch tenants are small, and the faults come from a fixed list of six. A system could learn the
  list from dev.
- The cheat's batch answer is weak: it pins values instead of finding the entry. So the batch part
  of the self-check shows that a careless patch harms history, not that the batches are hard.

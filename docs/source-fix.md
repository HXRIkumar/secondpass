# Source fix: one cause behind a batch of rejections

"400 invoices were rejected this morning. Is that 400 problems, or one?" Most of the time it is one: a
field-map entry that reads the wrong field or the wrong date pattern, or one customer record with a broken
tax number. I built `dev.secondpass.sourcefix` to find that one cause, propose the corrected field-map
entry, and prove the correction by replay before anyone applies it.

It is deterministic. It calls no model, so `usage` in the answer is always zero calls and zero cost; only
`seconds` is measured.

## Running it

```
SECONDPASS_HOME=/path/to/secondpass \
java -cp target/secondpass-0.1.0.jar dev.secondpass.sourcefix.BatchMain \
  --batch <batch dir> --tenant <tenant dir> --out <out dir>
```

It writes `<out dir>/batch_answer.json` in the contract's shape, plus two extra top-level fields:
`questions` (what a person has to decide when I refuse to patch) and `explain` (one entry per group).

## Method

1. **Fingerprint.** I validate every rejected invoice with the official rules and keep the fatal findings.
   Each finding's location becomes a plain path (`/Invoice/cac:AccountingCustomerParty[1]/...`); XSD
   findings, which have no location, are placed by the element name and the invalid value quoted in the
   message. I then link each finding to the field-map entries that write that path, using the tenant's
   own records for that invoice. A fingerprint is `rule@generic path`.

2. **Closed candidate space.** For each suspected entry I try only replacements built from the contract's
   own pieces: the same source field or another field of a record type the invoice links to (same record
   type first, then linked ones), combined with `identity`, `trim`, `upper`, `decimal:0` to `decimal:4`,
   the lookup tables the tenant already has, and 120 date patterns (six day/month/year orders, five
   separators, one- and two-digit day and month). I never invent a constant. Candidates are ordered by
   how small a change they are.

3. **Replay.** A candidate first has to regenerate every rejected invoice without a transform failure and
   change what the current entry wrote. Then I regenerate the history invoices (which pass today) and count
   how many would change: that is harm, and a transform failure on history counts as harm too. Only then do
   I validate: a sample of 16 rejected invoices, and for anything still standing, every rejected invoice.
   A candidate survives when it fixes rejected invoices and has zero harm.

4. **No guessing.** If the survivors all write the same values everywhere, I keep the smallest change. If
   they write different values, I name the entry as the cause, return no patch and put the competing
   candidates in `questions`, with the values each would write. History is what separates them: a
   candidate that changes a passing history invoice is out, so two candidates that both survive agree on
   every history invoice and there is nothing left to decide by. A survivor that reads a different source
   field is only patched when at least one history invoice shows it reproducing the value that passed.

5. **Master data.** If all the rejected invoices of a group come from one record and no history confirms
   a replacement, or if no replacement helps, the cause is the record: `source_record`, ref
   `<record_type>:<key>:<field>`. I patch a record only when removing spaces, dashes, dots and slashes
   from the stored value (nothing added, nothing changed) makes every invoice of the group clear. Otherwise it is a question, with the values history invoices used for
   that record as hints.

6. **Lookups.** When a lookup table has no entry for a key, I name the entry and the missing keys. The
   contract has no way to patch a lookup table, so I say so and return no patch.

7. **Leftovers.** Invoices that hold a value the field map does not give were changed after export; they
   are left out of the search and reported as `unknown`. Findings that no entry writes are `unknown` too.

There is a small, marked extension point, `RecordPatchSource`, for a per-invoice corrector to offer a value
for a broken record. I replay every offer and keep it only if every invoice of the group then clears.

## How I tested it

Everything is generated at test time: a synthetic tenant (sales documents, 40 customers, one seller), my
own invoice template, and a field map that produces invoices passing the official PINT AE 1.0.5 rules.
I then plant one fault and keep whatever the official rules reject as the batch:

- `date_swap_old_history`: the issue date is read as `MM/dd/yyyy`; history was exported with the old,
  correct `dd/MM/yyyy`. Every batch invoice has a day above 12.
- `date_swap_same_history`: the same fault, but the history was exported with the broken pattern too, so
  only days up to 12 got through. Those "passing" invoices mostly carry a swapped date.
- `licence_in_trn`: the buyer tax number is filled from the trade licence number.
- `missing_trim`: the buyer tax number entry lost its `trim`; some customers have it stored with spaces.
- `lookup_missing`: the country lookup table has no entry for one country.
- `bad_record_unfixable`: one customer's tax number has 14 digits. Nothing in the data says the right one.
- `bad_record_separators`: one customer's tax number is stored with dashes.
- `mixed`: the date fault and the lookup fault together, plus a few invoices edited after export (changed
  payable amount, changed type code).
- `ambiguous`: the buyer tax number is filled from the licence; two other customer fields both hold valid
  tax numbers, and history only covers customers where the two agree. The right answer is to refuse.

`SourceFixTest` checks each of these once. `SourceFixExperiment` plants each fault 24 times: 20 seeds at
50 invoices, 3 at 500 and 1 at 5,000, with a history of `max(20, min(batch size, 500))` passing invoices.
I grade every answer against what was planted, and I measure harm myself by applying the returned patches
to the history invoices, not by trusting the answer. From `results/sourcefix-planted.json` (pack
pint-ae 1.0.5, 10 CPUs):

| fault | runs | cause named | patch exactly right | wrong patch | correctly refused | history invoices changed | median seconds at 50 / 500 / 5,000 |
|---|---|---|---|---|---|---|---|
| date_swap_old_history | 24 | 1.0 | 1.0 | 0.0 | n/a | 0 | 0.64 / 1.83 / 25.56 |
| date_swap_same_history | 24 | 1.0 | 1.0 | 0.0 | 1.0 of 24 | 0 | 0.35 / 1.69 / 34.93 |
| licence_in_trn | 24 | 1.0 | 1.0 | 0.0 | n/a | 0 | 0.81 / 1.97 / 21.21 |
| missing_trim | 24 | 1.0 | 1.0 | 0.0 | n/a | 0 | 0.51 / 1.36 / 8.58 |
| lookup_missing | 24 | 1.0 | 1.0 | 0.0 | 1.0 of 24 | 0 | 0.02 / 0.24 / 2.56 |
| bad_record_unfixable | 24 | 1.0 | 1.0 | 0.0 | 1.0 of 24 | 0 | 0.25 / 0.71 / 5.58 |
| bad_record_separators | 24 | 1.0 | 1.0 | 0.0 | n/a | 0 | 0.25 / 0.88 / 7.44 |
| mixed | 24 | 1.0 | 1.0 | 0.0 | 1.0 of 72 | 0 | 0.28 / 1.11 / 12.14 |
| ambiguous | 24 | 1.0 | 1.0 | 0.0 | 1.0 of 24 | 0 | 0.27 / 1.02 / 15.44 |

"Patch exactly right" means the returned patches are exactly the planted ones, so for the faults where the
right answer is no patch it means no patch was returned. "Correctly refused" counts causes that should get
no patch and got none plus a question (for `mixed`: the lookup and the two kinds of edit, in each run).
The 5,000 column is a single run per fault.

In `date_swap_same_history` the history that passes today is often wrong. Of the 2,744 history invoices
across all runs whose real day and month differ, I flagged 2,744 as "pass, but most likely swapped" and
flagged nothing else (precision 1.0, recall 1.0). The answer names the entry as the cause and does not
patch it, because the fix would change every one of those passing invoices.

## Weaknesses

- **The numbers come from a world I built.** I designed the tenant, the template and the faults, and each
  fault has one clean shape. A perfect score here says the method holds on these faults; it is not a
  measure of accuracy on a real tenant's mess.
- **History is the only witness.** If no history invoice reaches a field, a replacement from another source
  field cannot be told apart from the truth. I then refuse instead of patching, which is safe but means
  more questions on new tenants.
- **One entry at a time.** I search replacements for one entry; two broken entries on the same invoice are
  found only if each one, fixed alone, clears its own findings.
- **Linking findings to entries is a heuristic.** It uses the finding's location and, for rules that point
  at a parent element, the field names in the rule's test. A rule that names a field my map does not write
  ends up `unknown`.
- **What an export does when a transform fails is my assumption.** The contract does not say; my fixture
  writes the raw source text.
- **Record patches only remove characters.** That proves the stored value was badly formatted, not that the
  digits are right. Anything beyond that is a question, or an offer from a `RecordPatchSource`.
- **Lookups cannot be patched** within the contract, so a missing key always ends in a question.
- **Cost.** About 3,500 candidates per suspected entry; a 5,000-invoice batch took up to 35 seconds here.

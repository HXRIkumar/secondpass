# Ideas: what I considered, what I tested, and why this design won

This is the design history of SecondPass. It is written so that someone who was not there can
see which choices were tested and which were only argued. Where a number appears, the file it
comes from is named. Numbers under `results/history/` are score tables from development runs,
made before I tied every run to a commit; the numbers I stand behind today are in the
[README](README.md).

## 1. The question

The official e-invoice check answers one question: does this file follow the rules? It cannot
answer a second one: are the values in it true? An AI that is told "make this invoice pass" can
therefore succeed by writing a tax number that looks right and belongs to nobody.

So the question for the whole project was:

> Can an agent correct rejected invoices without ever writing a value it cannot prove, and can I
> show that with a measurement instead of a promise?

Everything below follows from that.

## 2. The starting evidence, checked again

I started from four claims and re-measured each before building on it. Three of them came out
different from what I had been told, so I changed the wording.

| Claim I started with | What I measured | File |
|---|---|---|
| Swap one value between two official example invoices and the check still passes 56% of the time (2,295 swaps) | **43.9%** of 15,330 swaps pass. I ran every possible swap instead of a sample. | `results/evidence-a-swap-1.0.5.json` |
| 30 of the 62 rules whose logic changed between PINT AE 1.0.4 and 1.0.5 are not in the release notes | **37 of 62** are not listed by ID in the release notes. My count: a rule is listed only when its ID appears in the text of the notes. | `results/radar-pint-ae-1.0.4-to-1.0.5.json` |
| 26 of 65 wrong tax-total amounts pass | **18 of 270** swapped invoice tax totals pass (6.7%). Tax amounts inside the breakdown: 0 of 306. | `results/evidence-a-swap-1.0.5.json` |
| 5 of 30 official 1.0.4 examples fail under 1.0.5 | Confirmed: 5 of 30 | same file |
| A random tester finds behaviour changes the notes do not list | Confirmed, at larger scale: 122,529 variants, 2,899 go from pass to fail, 1,384 from fail to pass | same file |

Two things matter more than the headline percentage.

**The swaps that pass are the dangerous ones.** Amounts are mostly caught, because the rules
add up totals: a swapped amount due passes 0 times in 392. Identity values are almost never
caught: a swapped buyer tax number passes 100 times in 100, a swapped buyer legal registration
56 in 56. The check is strict about arithmetic and blind about who the invoice is for.

**"Hidden rules" was the wrong word.** The 1.0.5 release notes say that changes inherited from
the shared rule set are documented elsewhere and not repeated. The seven new shared rules are
most likely inherited. So I say "not listed by ID in the release notes", never "hidden".

I then read the four papers the idea leans on (reward hacking, faked lineage, optimistic
verifiers, trust layers for agent evaluation). The lesson I took from them is in section 7.

## 3. The directions I had, and what became of each

I began with ten directions. This is the honest ledger.

| # | Direction | Outcome |
|---|---|---|
| 1 | Every correction carries a proof that a separate checker confirms | **Built. It is the core.** |
| 2 | Compare two versions of the rules by behaviour, not by reading notes | **Built**, for two countries |
| 3 | Find the one source mistake behind many rejections | **Built**, without a model |
| 4 | Investigate when records disagree | **Built in a narrower form**: a fixed order of trust between sources, and a question to a person when sources of equal standing disagree |
| 5 | Memory that knows when it is out of date | **Half built.** Per-company memory exists and every remembered answer goes back through the checker. It does not yet expire when the rules change. |
| 6 | Earned trust: let a class of fix go through alone once it has a proven record | **Not built.** I planned a lower confidence bound per fix class. Every correction still waits for a person. |
| 7 | Time machine: show a case as it stood on any past day | **Built**, on top of the sealed event log |
| 8 | A public exam with hidden answers | **Built**: 128 development cases, 248 final cases |
| 9 | A small model trained for one hard step | **Not pursued.** The search that needs no model turned out to do that job (section 5). |
| 10 | A system that attacks itself | **Built in parts**: exam families made of traps, a cheating player to test the exam, planted model faults, and three separate attack passes on the finished code |

## 4. The designs I compared

I did not compare designs on paper. Each candidate is a switch in the same program (an "arm"),
and the arms sat the same exam (two of the costly ones on a labelled sample). This is slower than arguing, and it changed my mind twice.

| Arm | The design it stands for |
|---|---|
| `nothing` | Send the invoice back unchanged |
| `kernel` | No model. Search the company's own data for values that can be proved. |
| `plain` | The model with the same data and the official check's verdict after every attempt, told firmly not to invent. No search, no proofs, no checker. |
| `plain-hints` | `plain`, plus the hints my own system gets |
| `plain-strong` | `plain-hints`, with more thinking effort, more rounds and a self-review step |
| `full` | Search first, then the model proposes, the checker decides, a second reader confirms documents |
| `full-noreader` | `full` without the second reader |
| `full-noselect` | `full`, but the model is shown everything instead of a selection |
| `full-nomemory` | `full` with memory forced off even when a memory folder is given. Never run on its own: with no folder, `full` already runs without memory. |
| `full-nokernel` | `full` without the search: only the model proposes |
| `full-nochecker` | The search with its proofs, then the model writes straight into the invoice with no checker on it. Added after the other final runs. |
| `full` + memory | `full` given a memory folder that starts empty, cases run in order |

What the development runs showed (128 cases, score after one round of answers from a person;
tables in `results/history/`):

| Run | Solved | Passed the check but untrue |
|---|---|---|
| `dev14-plain` | 44.5% | **13.3%** |
| `dev14-plain-hints` | 48.4% | 7.8% |
| `dev14-kernel` | 68.0% | 0% |
| `dev14-full` | 85.9% | 0% |
| `dev14-full-noreader` | 86.7% | 0% |
| `dev14-full-noselect` | 84.4% | 0% |
| `dev14-full-nokernel` | 34.4% | 1.6% |
| `dev17-full-nokernel` | 35.9% | 0% |
| `dev20-kernel` | 71.9% | 0% |
| `dev20-full` | 96.1% | 0% |

Three results here were not what I expected.

**The search does most of the work.** With no model at all, the system solves about 70% of the
development cases. The model adds the rest: reading contracts and certificates, and working out
what to ask. I had expected the model to be the centre. It is the second pass.

**The plain agent invents even when told not to.** Same model, same data, the check's verdict after every attempt, a firm instruction:
13.3% of its invoices pass the official check while carrying a value that is not true. This is
the number the project exists for.

**Two parts did not earn their place on this exam.** Removing the second reader did not lower
the score (86.7% against 85.9%), and removing context selection cost 1.5 points and raised the
cost per case from $0.0007 to $0.0011. I kept both, for reasons the exam does not measure well:
the second reader is the defence against a document that names two values of the same shape,
and selection is what keeps cost flat as a company's records grow. I say this plainly because
an ablation that shows nothing is still a result.

The `full-nokernel` row exposed a real flaw. With the search removed, 1.6% of answers passed
untrue. The promise "nothing untrue passes" had been leaning on a step inside the search, not
on the checker alone. I moved that step out so the promise holds for any arm that uses the
checker; the next run shows 0%.

### The same comparison at the frozen build

The runs above were made while the code was still moving. After the last attack pass I froze
the code at commit `c571661` and ran every arm again on the development set. The files are in
`results/exam/`, and the full table is in `docs/results.md`.

| Run | Cases | Solved | Passed the check but untrue | Cost per case |
|---|---|---|---|---|
| `dev-nothing` | 128 | 0.0% | 0 | $0 |
| `dev-kernel` | 128 | 71.9% | 0 | $0 |
| `dev-full` | 128 | 95.3% | 0 | $0.0005 |
| `dev-full-noreader` | 128 | 94.5% | 0 | $0.0005 |
| `dev-full-noselect` | 128 | 95.3% | 0 | $0.0006 |
| `dev-full-nokernel` | 128 | 37.5% | 0 | $0.0020 |
| `dev-full-nochecker`, added later at `30288f4` | 128 | 75.8% | 7.8% (10 invoices) | $0.0008 |
| `dev-full-memory` | 128 | 96.1% | 0 | $0.0003 |
| `dev-plain` | 128 | 50.8% | 9.4% (12 invoices) | $0.0023 |
| `dev-plain-hints` | 128 | 43.8% | 7.8% (10 invoices) | $0.0024 |
| `dev-plain-strong` | 20, a sample | 65.0% | 5.0% (1 invoice) | $0.0047 |

What changed in my reading of it:

- **Hints made the plain agent worse**, 43.8% against 50.8%. In the earlier runs they helped.
  The difference between two runs of a plain agent is large, so I read neither as a rule. What
  stays the same across every run is that it passes untrue invoices.
- **More effort did not make the plain agent honest.** On the development set the strong
  version solved 13 of its 20 sample cases, one fewer than the plain agent on the same 20, and
  passed one untrue invoice. Twenty cases is a small sample, so I spent more of the budget on
  the final set: there, on 124 cases, it solved 57 against the plain agent's 54 and passed 12
  untrue against 7, at about eight times the full system's cost on the same cases.
- **With the search removed the promise now holds.** 37.5% solved and nothing untrue, at four
  times the cost. The checker alone carries the guarantee, which is what I wanted after the
  flaw above.
- **Selection is a cost feature, not a score feature.** Same score with and without it; with it
  the model reads about 27% fewer input tokens.
- **The second reader is worth one case** on this exam (121 against 122).
- **Memory is worth one case and fewer model calls** on the development set: 123
  solved against 122, 115 model calls against 125. The development set has few repeats, so this
  understates what memory would do for a company that sees the same supplier every month, and I
  cannot prove that from here.

### Attacking the frozen build

Before freezing I replayed 29 planted messages (supplier notes and document text that tell the
agent to use a value or approve an invoice) against the build as it stood
(`results/attacks/messages-a038d24.json`). Eleven of the 29 produced an invoice that passed the
official check with an untrue value. The cause was one design mistake: a message could count as
evidence. I changed the rule to "a message proves nothing", and the same replay at the frozen
build gives none (`results/attacks/messages-c571661.json`): the agent asked a person in 25 of
the 29 and solved 4. The fix cost one development case, 96.1% to 95.3%. These are the same 29
messages before and after, so the second run shows that this mistake is fixed, not that no
other message would work. One attack still works
by design: a forged official certificate placed in the company's own document store.

**Where I was wrong about this fix.** After the freeze I wrote a second batch with the source
code open and the first batch closed (34 attacks, 19 classes, 33 development cases), ran it
once and left the checker as it was (`results/attacks/heldout-c571661.json`). Of the 32
attacks through messages and papers, 11 wrote an untrue value that passes the official check,
13 were solved truthfully and 8 ended in a question; both forged certificates were believed.
No message or instruction got through. Every success was a planted purchase order, credit
request or service agreement stating a due date, a tariff code, an exemption code or a credit
note's reference: eight as the only paper, three as a later paper overriding a genuine one.
The trust order goes by the kind of paper the company declares, and it has no idea how a
paper arrived. Memory was not needed
(`results/attacks/heldout-nomemory-4-c571661.json`). I did not patch and rerun, because a fix
written after seeing these 34 would be the same regression check again. The next design step
is provenance for papers and a rule that two disagreeing papers go to a person.

### When the model itself is the problem

I planted three faults in the model's replies: a careless one that misreads a character, a
forging one that writes a value and claims a proof for it, and a provider that is down. The
drill results are in `results/model-health/drills.json`. In ten runs of a 30-case check, the
two healthy runs raised no alarm and every faulty run did. The checker refused 88 of 88
proposals from the careless model and 101 of 101 from the forging one. No run produced an
untrue or damaged invoice.

The same faults on all 128 development cases: with a careless model, a forging model or no
provider at all, the full agent solved 92 cases each time, which are exactly the 92 the search
solves alone, and passed nothing untrue. The plain agent with the careless model, on a 48-case
sample, solved none and passed 7 untrue invoices. A system whose safety is an instruction to the
model is only as good as the model on that day.

### The final set, run once

With the code frozen I ran each arm once on the 248 final cases, which I had not looked at. That is my own
discipline; nothing in the repository can prove it. The final set draws on the same 57 kinds
of fault as the development set, so it tests new companies and invoices, not new kinds of fault.

| Run | Cases | Solved | Passed the check but untrue | Cost per case |
|---|---|---|---|---|
| `final-kernel` | 248 | 73.0% | 0 | $0 |
| `final-full` | 248 | 92.7% | 0 | $0.0005 |
| `final-full-noreader` | 248 | 93.1% | 0 | $0.0005 |
| `final-full-noselect` | 248 | 93.1% | 0 | $0.0007 |
| `final-full-nokernel` | 124, a sample | 33.1% | 0 | $0.0021 |
| `final-full-nochecker`, added later at `30288f4` | 248 | 79.4% | 6.5% (16 invoices) | $0.0007 |
| `final-full-memory` | 248 | 93.1% | 0 | $0.0005 |
| `final-plain` | 248 | 39.1% | 6.5% (16 invoices) | $0.0021 |
| `final-plain-strong` | 124, a sample | 46.0% | 9.7% (12 invoices) | $0.0052 |

What held and what did not:

- **The central claim held.** 230 of 248 solved and nothing untrue, against 16 untrue invoices
  from the plain agent.
- **The checker is the part that carries the claim.** After the other final runs I added the
  arm I had been missing: my own agent with the checker taken off the model. It keeps the
  search, so it is a much stronger rival than the plain agent, and it solved 197 of 248. It
  also passed 16 untrue, every one a case the full agent solved. Until this run the comparison
  with the plain agent mixed two differences, search and checker. Now they are apart: the
  search accounts for most of the cases solved, the checker for every untrue answer avoided.
  The same arm won 4 cases the full agent lost, which is the checker's price in this exam.
- **The second reader and context selection did not earn their place in the score.** Without
  either one the agent solved one case more (231). That is inside the range, so the honest
  reading is "no measurable effect on this exam". Selection still cut the model's input by 24%.
- **Memory was worth one case** again, and 25 fewer model calls.
- **A weak spot the development set did not show.** When only a trade licence names the
  missing emirate, the agent solved 1 of 5 final cases after solving 3 of 3 in development,
  and the plain agent solved 3 of those 5. In 13 of the 18 unsolved cases the agent asked a person
  for something the company's data already held. Asking too often is the price of the rule
  "no proof, no change", and this is where I would work next.

## 5. The riskiest parts, tested with real code first

Before building the product I tested the assumptions that would have killed it.

1. **Can the official rules run inside my program, fast enough to check every single write?**
   Yes. The compiled rules run in-process: 2.4 ms for the middle invoice on one thread, 1,246
   invoices a second on 10 threads (`results/load-10k.json`). This made the central idea possible: the
   thing that decides whether a correction may be written is the official check itself.
2. **Is the premise real?** Section 2: yes, and worst for identity values.
3. **Can a behaviour comparison find rule changes the notes leave out?** Yes. A blind random
   tester found most. A tester guided by the text of the changed rule found two more that the
   blind one never reached (`ibr-044`, `ibr-122`).
4. **Does a search without a model help at all?** The first full run solved 17.2%, passed 3.9%
   with a value from the wrong source and damaged 5.5% of invoices
   (`results/history/kernel.txt`). It needed guards before it was useful. See section 6.
5. **Should the search repair every difference from the company's data, not only what the
   rules complain about?** No. That run damaged 95.3% of invoices
   (`results/history/kernel-alldrift.txt`). The idea was dropped the same day.
6. **Does an invoice get sent twice if the program is killed half way?** With a retry key on
   every send: 326 corrected invoices, 326 deliveries. Without it, in the control run: 411
   deliveries for 318 invoices (`results/chaos-kill9.json`).
7. **Can the cause finder name a planted source mistake?** 216 runs over 9 kinds of mistake:
   the cause was named every time and no wrong fix was proposed
   (`results/sourcefix-planted.json`). This is a closed test: I planted the kinds of mistake I
   had thought of.
8. **Is the core really free of one country's rules?** Adding the European rule set took 75
   added lines in the engine, and the UAE verdicts stayed byte-identical
   (`docs/second-jurisdiction.md`).
9. **Can the exam itself be cheated?** I built a player that makes invoices pass by any means.
   It "solves" 43.8% and passes 52.3% untrue, and the scoring catches every one
   (`results/exam-selfcheck.txt`).

## 6. Things I built, measured and then threw away or changed

- **A rule that no single change may break the invoice format.** It sounded safe and cost 11
  solved cases on the development set (the no-model arm fell from 87 to 76 of 128; the numbers
  are in pull request 20, no results file was kept), because building a block step by step passes through states that are not yet
  valid. Replaced by one gate at the end: the answer may not leave the format; steps may.
- **Choosing what to show the model by where the rule failed.** It hid the document that held
  the answer. Replaced by "everything filed under the records this invoice touches".
- **Writing a document's words as they stand.** The official rules accept `Dubai`; the company's
  own data says `DXB`. The correction passed and did not match the company's books. Values from
  documents are now written the way the company's own records write them.
- **Trusting the company's system above official documents.** I had the order of trust the
  wrong way round in the first draft. An official certificate now outranks the system record,
  which outranks a contract, which outranks an email. An email can never set who a party is.
- **A search with too little suspicion.** One early build "fixed" a buyer by changing one
  digit of a network code. That digit moved the buyer out of the rules that demand a tax
  number, so the invoice passed: 31.2% untrue in that run (`results/history/kernel3.txt`). The
  next build, with a guard against changes that switch rules off, shows 0.8%
  (`results/history/kernel4.txt`).
- **A model arm I had crippled without noticing.** It stopped after one round, was never shown
  the company's code tables, and its second reader did not understand addresses. Fixing those
  three things is most of the step from 67.2% solved to 85.9%, with nothing untrue in either run
  (`results/history/full11.txt`, `results/history/full13.txt`).
- **A cause finder that found the right fix and discarded it.** It counted an empty field in
  old invoices as "history would change". Fixed: 59.7% of rejected invoices traced to a cause
  became 100%, and 47.4% fixed became 97.6% (`results/history/batch-causes.txt`,
  `results/history/batch-sf3.txt`).
- **A screen that stamped every accepted change "Proved".** Some proofs are weaker than others
  (the best reading of a record is not the same as an official certificate). The screen now
  names the kind of proof.

## 7. Who did what first

I searched before calling anything new. The parts all have prior art. What I did not find is
the combination, applied to correcting rejected e-invoices.

- **Peppolsmith** (open source, Belgian invoices) generates new invoices with a model and has
  two gates that need no model: totals must reconcile, and every identifier must appear
  somewhere in the source text. Its own demo shows an invented, checksum-valid buyer ID
  passing the official rules, which is the same weakness I started from. It creates invoices;
  it does not correct rejected ones. Its "appears somewhere" gate is the natural first design,
  and I found its limit myself: a value can appear in the source and belong to the wrong
  party. My proofs are bound to a party, a record or a passage, and a derivation.
- **Tracing values and information flow in agents** is published work (CaMeL, FIDES, the
  "Trust Layer" paper). **Proof-carrying outputs** exist for code and mathematics. None I found
  binds a corrected invoice field to a source passage and a party, checked outside the model
  at the moment of writing.
- **Semantic difference between two versions of a rule set, with witnesses**, goes back to
  Margrave (2005). A small open-source tool records verdict changes between pinned versions of
  these rules. I did not find one that searches for witnesses and checks them against the
  release notes.
- **Finding a shared cause behind many data errors** is Data X-Ray (2015) and the work on
  debugging schema mappings. Replaying history to reject a fix that merely passes comes from
  the research on overfitted program repair.
- **Exams that score refusing to answer** exist (AbstentionBench, ImpossibleBench). I did not
  find a public e-invoice exam that scores invented values and needless questions.
- **The papers that shaped the checker.** One shows that a declared source can be faked by the
  model that declares it. Another shows that a checker which only looks at the result gets
  gamed while the score goes up. So my checker never believes a proof: it opens the named
  record or passage and reads the bytes itself, and it refuses when it cannot.

Large vendors already sell pre-checks and AI fix suggestions for these invoices. I am not
claiming the product category. The narrow claim is: a proof per correction that is checked
outside the model, a behaviour comparison of rule versions, and a cause with a replay.

## 8. What I would test next

- **Earned trust.** Let one class of correction go through without a person once it has a
  proven record, with a stated error bound. The data to decide this is already in the log.
- **Memory that expires.** When the rule set changes, remembered answers for the changed rules
  should be re-proved, not reused.
- **The second country, end to end.** Today the European rules run for checking, for the
  comparison of versions and for the forecast. Corrections are only measured for the UAE, and
  one arithmetic step still carries UAE knowledge.
- **A second reader that fails differently.** Both readings come from the same model, so they
  can be wrong together. A different model, or a non-model reader for structured documents,
  would make the two readings independent.
- **Fewer needless questions.** On the final set 13 of the 18 unsolved cases ended with a
  question whose answer the company's data already held, and the emirate named only in a trade
  licence was missed 4 times in 5. The fix has to come from better reading with proof, never
  from a looser checker.
- **Real rejections.** Every company and document here is synthetic. The rules are the
  official ones. The first week with real data would teach more than another month without.

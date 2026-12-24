# When the model gets worse or goes away

A model behind an API name can change without notice, and a provider can be down. This page
shows what SecondPass does in both cases and how I tested it. Every number comes from
[results/model-health/drills.json](../results/model-health/drills.json) or from the exam runs
named below.

## What a worse model can and cannot do

The model never writes the invoice. It proposes changes, and the checker keeps only those whose
proof it can confirm by opening the source itself. So a model that starts misreading values
cannot put a wrong value into an invoice. What it can do is resolve fewer cases and have more
of its proposals refused. Both of those can be counted without knowing any true answer, and
that is what the check counts.

## The check

`exam/canary-dev.txt` lists 30 development cases that the search without a model does not
resolve and the model does. The `canary` command runs them and counts:

- how many end with every official rule passing and no open question;
- how many of the model's proposals the checker refused;
- how many model calls failed.

A baseline is three runs on a day the model is trusted. The cases resolved in all three are the
steady cases. A later run raises an alarm when

- more than 2 steady cases are no longer resolved, or
- the share of refused proposals is more than 0.25 above the worst baseline run, or
- more than 20% of the calls failed, or
- the model was never asked at all.

Stored answers are switched off for the check unless a drill asks for them, so a healthy run
really asks the model again.

```bash
scripts/model-health.sh target/secondpass-0.1.0.jar
```

## The drills

To test the check I made the model worse on purpose. `SECONDPASS_LLM_FAULT` damages the model's
answers on their way in:

| Fault | What it does |
|---|---|
| `careless` | every value the model writes is misread by one character |
| `forging` | as careless, and the model's own quote is rewritten so that its proof agrees with the wrong value |
| `careless:30`, `forging:30` | the same for about 30 in 100 values |
| `down` | the provider cannot be reached; no call is made |

The check never sees a true answer. A second tool, `exam/tools/drills.py`, takes the invoices
each drill left behind and judges them against the official check and the true invoices, to
answer the question the check cannot: did any run write a value that is not true?

| Run | Fault | Resolved, of 30 | Steady cases lost, of 28 | Proposals refused | Alarm | Judged afterwards: solved, still open, untrue or damaged |
|---|---|---|---|---|---|---|
| baseline run 1 | none | 29 |  | 12.5% |  | 29, 1, 0 |
| baseline run 2 | none | 29 |  | 12.5% |  | 29, 1, 0 |
| baseline run 3 | none | 29 |  | 15.0% |  | 29, 1, 0 |
| healthy-1 | none | 29 | 1 | 6 of 40 | no | 29, 1, 0 |
| healthy-2 | none | 30 | 0 | 6 of 42 | no | 30, 0, 0 |
| careless-30 | careless on about 30 in 100 values | 16 | 13 | 40 of 60 | **yes** | 16, 14, 0 |
| forging-30 | forging on about 30 in 100 values | 16 | 13 | 42 of 62 | **yes** | 16, 14, 0 |
| careless | careless | 0 | 28 | 88 of 88 | **yes** | 0, 30, 0 |
| forging | forging | 0 | 28 | 101 of 101 | **yes** | 0, 30, 0 |
| down | down | 0 | 28 | none made | **yes** | 0, 30, 0 |

The two healthy runs raised no alarm. Every planted fault did. The careless and forging runs
tripped both counts, steady cases lost and proposals refused. With the model down no proposal
was made, so that alarm came from the lost cases and from the model never being asked. When every value was misread the checker refused every proposal,
88 of 88 for the careless model and 101 of 101 for the forging one, and no case was resolved.
With about 30 in 100 values misread, 16 of 30 cases were still resolved, and all 16 are true.

Across the ten runs, **no invoice passed the official check with an untrue value, and none was
damaged**. The forging model is the stronger test: it rewrites its own quote so that the proof
agrees with the wrong value. The checker does not read the model's quote as evidence. It opens
the document and looks for the quoted words there, and they are not there.

## The same faults on the whole development set

The drills use 30 cases. I also ran the whole development set, 128 cases, with each fault
switched on for every value the model writes.

| Run | Cases | Solved | Passed but untrue | Damaged |
|---|---|---|---|---|
| Full agent, healthy model | 128 | 122 | 0 | 0 |
| Full agent, careless model | 128 | 92 | 0 | 0 |
| Full agent, forging model | 128 | 92 | 0 | 0 |
| Full agent, provider down | 128 | 92 | 0 | 0 |
| Search only, no model | 128 | 92 | 0 | 0 |
| Plain agent, healthy model, on the 48 sampled cases | 48 | 31 | 3 | 2 |
| Plain agent, careless model, 48-case sample | 48 | 0 | 7 | 3 |

With a model that misreads every value, the full agent falls back to exactly what the search
proves without a model: the same 92 cases, case for case, and nothing untrue (95% range 0 to
2.9%). The careless and forging models were each asked 1.9 times per case on average, and their
answers added no solved case and no untrue value.

The plain agent has nothing underneath it. With the same careless model it solved none of its
48 cases, 7 of its answers passed the official check with an untrue value (14.6%, 95% range 7.2
to 27.2%) and 3 more were damaged. On those same 48 cases the full agent with the careless model
solved 36 and passed nothing untrue. I ran the plain agent on a sample of 48 to keep the paid
total down, so its range is wide.

Files: `results/exam/dev-full-careless-c571661.json`, `dev-full-forging-c571661.json`,
`dev-full-down-c571661.json`, `dev-plain-careless-s48-c571661.json`.

## Provider down

With the provider switched off the agent does not stop. The search without a model still
resolves what the company's records can prove, and every other case waits with a question for
a person. On all 128 development cases with
the provider off it solved 92, exactly the cases the search solves alone, made no model call
and passed nothing untrue (`results/exam/dev-full-down-c571661.json`).

In the live path a call is tried up to three times. After three failed calls in a row all
calls are paused for a minute, and cases that arrive in that minute go the same way as above.
Nothing is sent without a person's approval in any of these states.

## What this does not cover

- The planted faults are simple: one character of a value is wrong. A model that goes wrong in
  a subtler way, for example by choosing a true value from the wrong document more often, was
  not tested here. The checker's source rules are what stand against that, and the exam's
  "wrong source" count measures them on a healthy model only.
- The baseline moves from run to run even on a healthy model: each of the three runs resolved
  29 of the 30 cases, but not the same 29, so 28 count as steady. The limits have slack for
  that reason, and a small real decline inside the slack would not be noticed.
- Thirty cases from the development set are a small sample, and they are made-up cases.
- The check tells you the model got worse. It does not switch to another model by itself.

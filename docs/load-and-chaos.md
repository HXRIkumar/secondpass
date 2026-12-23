# Load and chaos results

I wrote two experiments for the store and the sending path. Every number below comes from
`results/chaos-kill9.json` or `results/load-10k.json`. Both were produced on one laptop (10 CPUs,
macOS, Java 25.0.1). The mock access point, the senders and the store all ran on that same machine.
Each figure comes from a single run, so read them as orders of magnitude, not as benchmarks.

How to run them (both need `SECONDPASS_HOME` pointing at the folder that holds `vendor/`):

```
SECONDPASS_HOME=/path/to/secondpass scripts/chaos-kill9.sh   # results/chaos-kill9.json
SECONDPASS_HOME=/path/to/secondpass scripts/load-10k.sh      # results/load-10k.json
```

## Exactly once under kill -9

Setup:

- 300 approved corrections are sent by 4 sender processes, each with 2 threads.
- The access point is a separate process that validates every invoice against the official rules.
- While the outbox drains, I kill senders and the access point with `kill -9` and restart them.
- I also switch on "drop the answer after storing" for 30% of requests, so the sender believes it
  failed even though the network kept the invoice.
- I fire bursts of 429 and 503 answers.
- I try to approve a second version of an invoice while the first is still in flight.

With idempotency keys (the design), the run passed every check:

- **Chaos applied:** 46 sender kills (36 rows in flight when they happened) and 6 access-point
  kills (41 rows in flight). 59 answers were dropped after the invoice was stored.
- **Delivery:** all 300 invoices were delivered exactly once. 0 were delivered twice, 0 were lost
  and 0 receipts mismatched.
- **Retries:** the access point recognised 103 retries as duplicates and answered with the
  original receipt.
- **Second versions:** all 34 attempts were refused.
- **Audit chain:** intact, with 900 events checked.
- **Buyer feed:** 300 outcomes recorded, at most one per case.
- **Time:** the outbox drained in 40.7 s.

Without idempotency keys (the control), the same chaos (31 sender kills and 5 access-point kills
this time, since kills are random) produced 400 deliveries for 300 invoices:

- 78 invoices arrived more than once, one of them 5 times.
- That is 100 duplicate deliveries.
- The buyer feed then carried 100 events with no matching row.

The outbox and the lease are not enough on their own: the key is what makes a retry after an
ambiguous failure safe.

## Load: 10,000 rejected invoices, 5 tenants

I built 10,000 invoices from the 31 passing examples that still pass after their ID is replaced.
Each one gets one deliberate break, in six kinds:

- impossible date
- unknown currency
- missing issue date
- unknown type code
- wrong customization ID
- missing currency

All 10,000 were rejected by the rules. The most frequent fatal rules were the XML schema check
(3,348) and `ibr-126`, `ibr-co-15` and `ibr-sr-65` (3,317 each).

### Each stage on its own

| Stage | Throughput | Latency p50 / p95 / p99 |
|---|---|---|
| Validation, 1 thread (1,000 invoices) | 507.0 invoices/s | 1.7 / 3.9 / 5.6 ms |
| Validation, 10 threads (10,000 invoices) | 1,074.3 invoices/s | 4.4 / 32.9 / 71.7 ms |
| Append, 1 writer, 1 event per commit | 1,614.7 events/s | 0.2 / 1.5 / 6.0 ms |
| Append, same with `PRAGMA fullfsync=ON` | 186.8 events/s | 4.3 / 10.1 / 27.0 ms |
| Append, 1 writer, 100 events per commit | 5,088.1 events/s | 9.7 / 57.8 / 147.9 ms per commit |
| Append, 4 writers on one tenant | 2,958.0 events/s | 0.1 / 0.4 / 3.3 ms (max 604.1) |
| Append, 8 writers on one tenant | 4,936.9 events/s | 0.1 / 0.2 / 0.4 ms (max 365.0) |
| Append, 5 writers on 5 tenants | 18,880.9 events/s | 0.2 / 0.4 / 1.2 ms |
| Approve into outbox, 1 thread | 5,109.9 approvals/s | n/a |
| Outbox drain, 5 tenants × 4 threads, no rules at the access point | 3,252.8 rows/s | 10,000 rows in 3.1 s, 0 dead |
| Outbox drain, 1 tenant × 8 threads, rules at the access point | 991.1 rows/s | 1,000 rows in 1.0 s, 0 dead |

The append and outbox runs had 0 write errors, and every hash chain verified complete.

### The whole pipeline with a stand-in model

The pipeline steps for each case are:

1. Open the case.
2. Validate the invoice and log the findings.
3. Ask the model.
4. Log the proposed repair.
5. Re-validate the repair and log the verdict.
6. Approve it into the outbox.
7. Send it.

The model is a stub. Its settings are my assumptions, not measurements of any real model:

- latency uniform between 400 and 1,200 ms
- 600 requests per minute on a rolling window
- $0.0043 per call
- a $5.00 spend cap
- 2% of calls fail

| | 2 model calls at once | 16 model calls at once |
|---|---|---|
| Sent (with receipt) | 215 in 90.4 s (stopped at my 90 s limit) | 1,162 in 91.4 s |
| Parked at the spend cap | 0 | 8,838 |
| Receipts per second | 2.4 | 12.7 |
| Model calls, throttled answers, failed calls | 220, 0, 3 | 1,181, 723, 19 |
| Spent | $0.9245 | $4.9966 |
| Model wait p50 / p95 / p99 | 845.7 / 1,163.1 / 1,198.1 ms | 814.1 / 1,193.0 / 30,414.5 ms |
| Intake (open, validate, log) p50 / p99 | 3.4 / 12.8 ms | 2.6 / 26.4 ms |
| Verify and approve p50 / p99 | 6.4 / 21.4 ms | 4.1 / 17.0 ms |
| Arrival to receipt p50 / p95 | 46,621.0 / 85,529.0 ms | 29,575.7 / 87,172.0 ms |
| Max queue depth: intake, model, verify, outbox | 8,210, 9,987, 1, 1 | 7,688, 9,917, 1, 3 |
| Pipeline errors, dead sends | 0, 0 | 0, 0 |

**What saturates first.** In both runs, the model saturated first.

- Intake emptied a queue of all 10,000 invoices within the first 7 seconds. After that, the model
  queue held almost everything.
- The intake threads were busy only 5.6% and 5.2% of the time.
- The verify queue and the outbox never held more than 3 items.
- With 2 calls at once, the limit is concurrency: about 146 calls a minute against an allowance
  of 600.
- With 16 calls at once, the rolling-minute limit hits within about 30 s. The timeline shows
  `sent` stuck at 594 from second 32 to second 56 while every worker waits for the window to roll.
  That stall is the 30 s p99 model wait.
- After the stall, the spend cap ends the run: $5.00 buys 1,162 repairs at $0.0043 per call, and
  the other 8,838 cases are parked to wait for a person.
- The JSON reports `model_rpm_used_share` = 1.292 for this run. That is not a breach of the limit:
  a rolling 60 s window allows two full minutes of calls in a 91 s run.

**What I changed to push the limit.**

- Raising model concurrency from 2 to 16 raised receipts per second from 2.4 to 12.7 and spent
  the whole budget in about 90 s.
- Batching 100 appends per commit raised one writer from 1,614.7 to 5,088.1 events/s.
- Giving each tenant its own file raised five writers to 18,880.9 events/s.
- Earlier I fixed a real failure: opening many handles on one file at the same moment failed with
  SQLITE_BUSY. The cause was that I set the busy timeout only after switching to WAL. I now set it
  before the switch and retry the switch.

**What remains.**

- The model is the bottleneck by two orders of magnitude, and the next fix is on my side of it:
  pace calls at 10 per second instead of bursting to the limit and then stalling.
- End-to-end latency is mostly queue wait. Cases are served first come, first served, so the last
  arrivals wait the longest (p95 about 87 s). Fairness across tenants and priority by due date
  are not done.
- With 10 threads, validation runs only 2.1× faster than with one, and p99 grows to 71.7 ms. I
  have not profiled why.

## What failed or is weak

- **Durability on macOS.** With `synchronous=FULL` but no `fullfsync`, a commit is not forced
  through the drive's own cache on macOS. Turning `fullfsync` on cut single-writer appends from
  1,614.7 to 186.8 events/s. The store does not turn it on today. The chaos run proves survival
  of process kills, not of power loss.
- **No external anchor.** The hash chain detects any edited or deleted event, but nothing outside
  the file records the head hash. Someone who rewrites the whole chain from a point onward would
  not be caught.
- **Buyer rejections block a new version.** A rejection is recorded, but the outbox row stays
  `sent`. The rule "one live version per invoice" then refuses the corrected version until
  someone decides how a rejected row is retired.
- **Access-point counters reset on restart.** The counters for slow, 429 and 503 answers are in
  memory. In the chaos JSON they show only the last access-point process. Stored, dropped and
  duplicate counts come from its database and are complete.
- **Results depend on the run.** Kills are random, so the kill counts and the duplicate numbers
  without keys differ from run to run. A short trial run of the load test that I did not keep gave
  noticeably different append rates on the same machine.
- **Everything shares one machine.** The access point, the senders and the store ran on one
  machine, so there is no network latency and no real disk contention from other services.

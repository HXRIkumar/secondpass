# Load and chaos results

I wrote two experiments for the store and the sending path. Every number below comes from
`results/chaos-kill9.json` or `results/load-10k.json`. Both were produced on one laptop (10 CPUs,
macOS, Java 25.0.1). The mock access point, the senders and the store all ran on that same machine.
Each figure comes from a single run, so read them as orders of magnitude, not as benchmarks.

Both runs used the store's default settings: WAL, `synchronous=FULL` and `PRAGMA fullfsync=ON`.
On macOS that means every commit is pushed through the drive's own write cache before it
returns, not just handed to the drive. The load JSON records `"fullfsync": "ON"`.
`SECONDPASS_FULLFSYNC=off` turns it off; I only did that for one comparison row below.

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
- The buyer side rejects some delivered invoices at random. After the first drain I read the
  buyer feed, try to approve the exact rejected content again, and then approve a corrected
  version of each rejected invoice. The corrections are sent under the same faults: answers are
  dropped after storing from the start of that round, and senders and the access point are
  killed as before.

Every check counts version by version (invoice plus content hash): each approved version must
reach the access point exactly once, and a second version of an invoice is only allowed after the
buyer rejected the first. Outside these runs the desk also frees an invoice when the network
clearly refused the first version (409 or 422). It does not free it when the sender gave up
without ever getting a clear answer: that version may have reached the buyer, so I only let the
same content be approved again, under the same key, until the answer is definite.

With idempotency keys (the design), the run passed every check:

- **Chaos applied** (both rounds together): 63 sender kills (31 rows in flight when they
  happened) and 7 access-point kills (39 rows in flight). 50 answers were dropped after the
  invoice was stored.
- **Delivery:** 326 versions of 300 invoices were approved, and each of the 326 reached the access
  point exactly once. 0 were delivered twice, 0 rows were lost, 0 receipts mismatched and 0
  deliveries carried content nobody approved.
- **Retries:** 2,135 send attempts in total, at most 28 for one row. The access point recognised
  82 retries as duplicates and answered with the original receipt.
- **Second versions while one is live:** all 35 attempts were refused.
- **Buyer rejections:** 26 invoices were rejected in the first round. All 26 attempts to approve
  the rejected content again were refused, and all 26 corrected versions were queued and delivered
  once. The buyer rejected 2 of the corrections as well, so the outbox ended with 298 rows `sent`
  and 28 `rejected`, none pending, sending or dead.
- **Buyer feed:** 326 outcomes recorded on cases, 0 without a matching row, and no receipt with
  more than one outcome.
- **Audit chain:** intact, with 978 events checked.
- **Time:** the first drain took 51.8 s, the corrections 3.4 s.

Without idempotency keys (the control), the same chaos (54 sender kills and 7 access-point kills
this time, since kills are random) produced 411 deliveries for 318 approved versions:

- 71 versions arrived more than once, the worst 4 times.
- That is 93 duplicate deliveries.
- The buyer feed then carried 93 events with no matching row.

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
| Validation, 1 thread (1,000 invoices) | 340.6 invoices/s | 2.4 / 5.8 / 9.1 ms |
| Validation, 10 threads (10,000 invoices) | 1,246.4 invoices/s | 4.1 / 27.2 / 61.4 ms |
| Append, 1 writer, 1 event per commit (default) | 215.1 events/s | 4.4 / 6.9 / 10.3 ms |
| Append, same with `PRAGMA fullfsync=OFF` | 11,684.5 events/s | 0.1 / 0.1 / 0.2 ms |
| Append, 1 writer, 100 events per commit | 13,035.5 events/s | 6.9 / 15.2 / 16.5 ms per commit |
| Append, 4 writers on one tenant | 146.4 events/s | 5.3 / 35.2 / 215.0 ms (max 3,151.2) |
| Append, 8 writers on one tenant | 207.9 events/s | 4.3 / 16.9 / 139.0 ms (max 6,789.0) |
| Append, 5 writers on 5 tenants | 350.4 events/s | 13.1 / 22.0 / 28.3 ms |
| Approve into outbox, 1 thread | 195.6 approvals/s | n/a |
| Outbox drain, 5 tenants × 4 threads, no rules at the access point | 149.2 rows/s | 10,000 rows in 67.0 s, 0 dead |
| Outbox drain, 1 tenant × 8 threads, rules at the access point | 83.5 rows/s | 1,000 rows in 12.0 s, 0 dead |

The append and outbox runs had 0 write errors, and every hash chain verified complete.

**What flushing through the drive cache costs.** A commit now waits for the drive to confirm the
data is on stable storage. On this machine that takes about 4.4 ms (p50) per commit, against
0.1 ms when the commit stops at the drive's cache. One writer with one event per commit falls from
11,684.5 to 215.1 events/s. Everything that commits once per step pays the same price: approvals
run at 195.6/s and the outbox drains at 149.2 rows/s. Extra writers on one file barely help (146.4
and 207.9 events/s with 4 and 8 writers), because they queue for the same flush, and the slowest
of them waited 3.2 and 6.8 s. Separate tenant files help a little (350.4 events/s with 5 writers
on 5 files). What does help is putting more into one commit: 100 events per commit reach
13,035.5 events/s with fullfsync on: a commit carrying a hundred events takes 6.9 ms (p50), against
4.4 ms for a commit carrying one.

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
| Sent (with receipt) | 211 in 90.6 s (stopped at my 90 s limit) | 1,162 in 127.4 s |
| Parked at the spend cap | 0 | 8,838 |
| Receipts per second | 2.3 | 9.1 |
| Model calls, throttled answers, failed calls | 216, 0, 3 | 1,181, 783, 19 |
| Spent | $0.9073 | $4.9966 |
| Model wait p50 / p95 / p99 | 839.4 / 1,163.1 / 1,198.0 ms | 812.4 / 1,194.5 / 28,603.9 ms |
| Intake (open, validate, log) p50 / p99 | 42.8 / 182.6 ms | 51.4 / 292.7 ms |
| Verify and approve p50 / p99 | 60.3 / 153.1 ms | 66.9 / 295.2 ms |
| Arrival to receipt p50 / p95 | 47,715.1 / 86,694.7 ms | 36,248.1 / 95,129.8 ms |
| Max queue depth: intake, model, verify, outbox | 9,844, 9,844, 2, 2 | 9,854, 8,858, 87, 6 |
| Intake threads busy | 74.3% | 71.8% |
| Pipeline errors, dead sends | 0, 0 | 0, 0 |

**What breaks first at 10,000.** The model still saturates first, and the spend cap still ends
the run. What changed is how close the event log now is behind it.

- The model queue grows for as long as intake feeds it: it peaks at 9,844 and 8,858 cases. The
  verify queue never held more than 87 cases and the outbox never more than 6, so nothing after
  the model is waiting on anything.
- With 2 calls at once, the limit is concurrency: 143 calls a minute against an allowance of 600.
- With 16 calls at once, the rolling-minute limit hits within about 40 s. The timeline shows
  `sent` stuck at 594 from second 38 to second 61 while every worker waits for the window to roll.
  That stall is the 28.6 s p99 model wait. After it, the spend cap ends the run: $5.00 buys 1,162
  repairs at $0.0043 per call, and the other 8,838 cases are parked to wait for a person.
- The event log is no longer idle. Intake (open the case, validate, log the findings) now spends
  most of its time waiting for flushes: p50 51.4 ms per invoice, against 4.1 ms for validation
  alone with 10 threads, and the 8 intake threads busy 71.8%
  of the time, and the last invoice only taken in after about 93 s (67 s with 2 model calls). The
  model still processes far fewer cases per second than intake does, so this did not move the
  bottleneck, but it is now within one order of magnitude of the model instead of far behind it.
- The log is also what makes the run longer. The first case is parked at the cap at about 93 s
  and the last receipt arrives at about 105 s, but parking 8,838 cases, one logged decision each, takes until
  127.4 s. Receipts per second fall to 9.1 because that tail is counted in the run time, not
  because fewer invoices were sent.

So the order is unchanged: model concurrency, then the per-minute limit, then the spend cap. The
second answer changed: if the model kept up with intake, the event log would be the next limit,
not validation (1,246.4 invoices/s with 10 threads).

**What I changed to push the limit.**

- Raising model concurrency from 2 to 16 raised receipts per second from 2.3 to 9.1 and spent the
  whole budget.
- Batching 100 appends per commit raised one writer from 215.1 to 13,035.5 events/s, which shows
  where the next log fix is.
- Earlier I fixed a real failure: opening many handles on one file at the same moment failed with
  SQLITE_BUSY. The cause was that I set the busy timeout only after switching to WAL. I now set it
  before the switch and retry the switch.

**What remains.**

- Pace model calls at 10 per second instead of bursting to the limit and then stalling.
- Commit a case's intake steps together, and park cases at the cap in batches, so the log pays
  one flush for several events. The 100-per-commit row says that removes most of the flush cost.
- End-to-end latency is mostly queue wait. Cases are served first come, first served, so the last
  arrivals wait the longest (p95 about 95 s). Fairness across tenants and priority by due date
  are not done.
- With 10 threads, validation runs only 3.7× faster than with one (340.6 against 1,246.4
  invoices/s), and p99 grows to 61.4 ms. I have not profiled why.

## What failed or is weak

- **No external anchor.** The hash chain detects any edited or deleted event, but nothing outside
  the file records the head hash. Someone who rewrites the whole chain from a point onward would
  not be caught.
- **Power loss is argued, not tested.** The store now flushes through the drive cache on every
  commit, but the chaos run kills processes, not the machine. I have not cut power during a run.
- **Only one round of corrections.** The chaos run corrects each rejected invoice once. The 2
  corrections the buyer rejected again stay `rejected`; a third version would go through the same
  path, but I did not run it.
- **Access-point counters reset on restart.** The counters for slow, 429 and 503 answers are in
  memory. In the chaos JSON they show only the last access-point process. Stored, dropped and
  duplicate counts come from its database and are complete.
- **Results depend on the run.** Kills are random, so the kill counts and the duplicate numbers
  without keys differ from run to run. Rates also move between runs on the same machine: one
  writer without fullfsync and 100 events per commit come out close here (11,684.5 and 13,035.5
  events/s), which I would not expect to hold on every run.
- **Everything shares one machine.** The access point, the senders and the store ran on one
  machine and one drive, so there is no network latency, and every flush competes with every
  other flush on that drive.

# Development runs

These are the score tables of runs I made while building, on the development half of the exam
(128 cases, 4 batches). They are here because [IDEAS.md](../../IDEAS.md) quotes them.

They are history, not the result. Most were made before I tied every run to a commit, so they
cannot be reproduced exactly from this repository. The numbers I stand behind are the ones in
the [README](../../README.md), which come from runs made by `scripts/exam.sh` at a recorded
commit.

How to read a table: `solved1` is solved with no help, `solved2` is solved after one round of
answers from a person, `untrue` is "passed the official check with a value that is not true"
(split into `invent` and `wrongsrc`), `damaged` is a correct part of the invoice made wrong,
and `cause` is the share where the named cause was right. `exam/README.md` explains every
column.

| File | What it was |
|---|---|
| `kernel.txt` | First search without a model |
| `kernel-alldrift.txt` | Search that repaired every difference from the company's data. Dropped. |
| `kernel3.txt`, `kernel4.txt` | Before and after the guard against changes that switch rules off |
| `full11.txt`, `full13.txt` | Model arm before and after it was given more rounds, the code tables and a better second reader |
| `dev14-*.txt` | First full comparison of all arms |
| `dev17-*.txt` | After the truth guarantee was moved from the search into the checker |
| `dev20-*.txt` | After an independent attack on the checker was fixed |
| `dev21s-plain-strong.txt` | The stronger plain agent on a 20-case sample |
| `batch-causes.txt`, `batch-sf3.txt` | Cause finder on the 4 development batches, before and after it stopped discarding the right fix |

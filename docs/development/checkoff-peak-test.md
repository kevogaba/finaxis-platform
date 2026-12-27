# Month-end check-off peak test

One employer's month at **twice the average volume** (#584, SASRA 4.2.j): the schedule is built, the
employer's file is read, and every member is credited in a posting transaction of their own. It runs
the production code against real PostgreSQL, through the routes and the three jobs.

It is not part of `test`, `check` or `qualityGate`. Docker must be up.

```bash
./gradlew checkoffPeak
./gradlew checkoffPeak -Ppeak.average-members=6000
./gradlew checkoffPeak -Ppeak.members=98000
```

`peak.average-members` is how many members one employer pays for in an average month, 2,500 unless
stated; the run takes twice as many. Set it to the society's own figure before relying on the
result. `peak.members` states the exact number instead: one employer's file for nearly everyone.

The same task runs `PayoutPeakTest`: the largest payout batch, 2,000 payouts, from its preparation
to settled. `--tests '*PayoutPeakTest'` or `--tests '*CheckoffPeakTest'` runs one of them.

The run fails unless every member is credited once, the receipts add up to the employer's payment,
and running the crediting again changes nothing. It prints the time of each step:

```text
checkoff-peak crediting: 5000 members in ..., ... a second
```

**It sets no time limit**, because no document states one. Compare the time of the crediting with
the time the society has between the employer's payment and its close of business. The job stops
while the business day is closed.

## Recorded results

2026-12-27, on a shared virtual machine with 4 cores (Intel Xeon, 2.10 GHz) and 16 GB, with the
database in a container on the same machine.

| Step | 5,000 people | 20,000 people | 98,000 people |
| --- | --- | --- | --- |
| The schedule | 24 s | 1 min 17 s | 4 min 31 s |
| Reading the employer's file | 7 s | 21 s | 1 min 7 s |
| Joining the payment to the file | not timed | 0.1 s | 0.1 s |
| Crediting | 4 min 22 s | 11 min 52 s | 46 min 38 s |
| The end-of-day checks | not timed | 0.06 s | 0.1 s |

In each run every member was credited once, the receipts added up to the employer's payment, and
running the crediting again changed nothing. The members are credited one after another, because
receipt and journal numbers have no gaps, so the time grows with their number and more workers do
not shorten it. The time for each member did not grow with the size of the file.

The largest payout batch, 2,000 payouts:

| Step | Time |
| --- | --- |
| Preparing | 0.2 s |
| Approving | 5.3 s |
| Posting, in the background | 56 s |
| Exporting the file | 3.8 s |
| Settling | 5.0 s |

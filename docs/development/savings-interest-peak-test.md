# Savings interest peak test

A day and a month's end of the savings of **the largest society known, 98,000 members** (#602): each
account earns each day, and at the month's end each is paid less the tax. It runs the production
code of the end of a day against real PostgreSQL.

It is not part of `test`, `check` or `qualityGate`. Docker must be up.

```bash
./gradlew savingsInterestPeak
./gradlew savingsInterestPeak -Ppeak.accounts=5000
```

`peak.accounts` is how many savings accounts the society has. The accounts are planted with SQL as
copies of one real saver; the interest is worked out, posted and paid by the application.

The run fails unless every account earns, every account is paid once, and running the month's end
again pays nothing. It prints the time of each step:

```text
interest-peak the month's end: 98000 accounts in ...
```

**It sets no time limit**, because no document states one. The job runs once the business date has
moved, beside the society's work, and a period waits for the interest of its last day before it can
be closed.

## Recorded result

2026-12-28, on a shared virtual machine with 4 cores (Intel Xeon, 2.10 GHz) and 16 GB, with the
database in a container on the same machine:

| Step | 2,500 accounts | 98,000 accounts |
| --- | --- | --- |
| A day | 0.2 s | 6 s |
| The 28 days after it | 3 s | 1 min 26 s |
| The month's end, paid less the tax | 0.6 s | 17 s |

Every account earned, each was paid once, and running the month's end again paid nothing.

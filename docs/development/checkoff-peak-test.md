# Month-end check-off peak test

One employer's month at **twice the average volume** (#584, SASRA 4.2.j): the schedule is built, the
employer's file is read, and every member is credited in a posting transaction of their own. It runs
the production code against real PostgreSQL, through the routes and the three jobs.

It is not part of `test`, `check` or `qualityGate`. Docker must be up.

```bash
./gradlew checkoffPeak
./gradlew checkoffPeak -Ppeak.average-members=6000
```

`peak.average-members` is how many members one employer pays for in an average month, 2,500 unless
stated; the run takes twice as many. Set it to the society's own figure before relying on the
result.

The run fails unless every member is credited once, the receipts add up to the employer's payment,
and running the crediting again changes nothing. It prints the time of each step:

```text
checkoff-peak crediting: 5000 members in ..., ... a second
```

**It sets no time limit**, because no document states one. Compare the time of the crediting with
the time the society has between the employer's payment and its close of business. The job stops
while the business day is closed.

## Recorded result

2026-12-27, on a shared virtual machine with 4 cores (Intel Xeon, 2.10 GHz) and 16 GB, with the
database in a container on the same machine and 2,500 average members, so 5,000 were paid for:

| Step | Time | Members a second |
| --- | --- | --- |
| The schedule | 24 s | 210 |
| Reading the employer's file | 7 s | 755 |
| Crediting | 4 min 22 s | 19 |

Every member was credited once, the receipts added up to the employer's payment, and running the
crediting again changed nothing. The members are credited one after another, so the time grows with
their number.

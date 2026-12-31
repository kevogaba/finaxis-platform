# Loan repayment peak test

Month-end repayments of loans by check-off at **twice the average volume** (#619): every loan earns a
month of interest, one employer's list asks for each instalment, its file is read, and every loan is
repaid in a posting transaction of its own. It runs the production code against real PostgreSQL.

It is not part of `test`, `check` or `qualityGate`. Docker must be up.

```bash
./gradlew loanRepaymentPeak
./gradlew loanRepaymentPeak -Ppeak.members=500
```

`peak.average-members` is how many borrowers one employer pays for in an average month, 2,500 unless
stated; the run takes twice as many. `peak.members` states the exact number instead. The loans are
paid out one by one before the clock starts.

The run fails unless every loan is repaid once, the repayments add up to the employer's payment, no
loan is left late, and running the crediting again changes nothing. It prints the time of each step:

```text
loan-peak repaying: 5000 loans in ...
```

**It sets no time limit**, because no document states one. Compare the time of the repaying with the
time the society has between the employer's payment and its close of business.

## Recorded result

2026-12-30, 5,000 loans, in a shared container with 4 processors and 16 GB, PostgreSQL in Docker on
the same machine:

| Step | Time |
| --- | --- |
| A month of daily interest (30 days) | 48 s |
| The employer's list | 35 s |
| Reading the file | 3 s |
| Repaying every loan | 3 min 3 s, about 27 a second |

A society's own hardware and volume decide what it can expect, so the go-live conditions ask for a run
there.

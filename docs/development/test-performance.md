# Test Suite Performance

How long the suite takes, where that time goes, and the rules that keep it fast. The suite is
the slowest part of `./gradlew qualityGate`, which CLAUDE.md requires before every push, so its
wall time is paid by every change.

## Benchmark

The benchmark is the CI **Quality Gate** job: a mean of **20.6 min** (median 21.0) over the last
20 green runs before this work, of which `:test` was about 19 min. The runner is GitHub's
`ubuntu-latest` for a public repository: 4 vCPU and 16 GB.

Each strategy below was measured locally on a 4-CPU, 15 GB machine (the same shape) with
`./gradlew test`, the JaCoCo agent attached as in CI, images already pulled, one full run per
step. "Test phase" is the first test class's start to the last one's end, read from the JUnit XML
reports; the Gradle figure is the whole `./gradlew test` invocation.

## Where the time went

The baseline run (406 classes, 3,586 tests) took 20.5 min of test phase:

| Bucket | Time | Why |
|---|---|---|
| Spring context boots | 539 s (63 boots) | 44% of the run |
| ...of which container starts | ~198 s | every context started its own servers |
| ArchUnit bytecode imports | ~160 s | re-imported for every rule method |
| JobRunr-driven integration tests | ~250 s | real 5 s polls and retry back-offs |
| Flyway migrations | 19 s (52 runs) | small; not worth optimising |

## Strategies and their savings

| Step | Change | Test phase | Saved | `./gradlew test` |
|---|---|---|---|---|
| R0 | Baseline | 20.48 min | | 1,271 s |
| R1 | Shared PostgreSQL, RabbitMQ and LGTM per test JVM | 16.43 min | 4.05 min | 1,008 s |
| R2 | One ArchUnit import per test JVM | 14.26 min | 2.17 min | 878 s |
| R3 | Two test JVMs (and two order dependencies fixed) | 10.18 min | 4.08 min | 636 s |
| R4 | CI pulls the test images during compilation | CI only | 50-72 s of pulls | |
| R5 | CI runs the tests as three shards on three runners | CI only | slowest shard 5.46 min | |

Together: **20.48 min to 10.18 min of test phase (-50%)**, every test still passing.
Steps R4 and R5 shorten CI only.

The suite then more than doubled, to 910 classes and 7,717 tests, and its test phase tripled. A
second round halved it again: see "The second round" below.

### 1. One PostgreSQL and LGTM server per test JVM

The suite builds about forty distinct Spring contexts, and each declared its containers as
`@Bean`s, so each context started - and on eviction from the context cache stopped - its own
PostgreSQL, Redis and, where imported, RabbitMQ and the Grafana LGTM stack: 111 container starts
per run, with up to 21 PostgreSQL servers alive at once on a 4-CPU runner.

`SharedTestContainers` starts one of each per test JVM, on first use, and gives every context
what a fresh container gave it (it also shared RabbitMQ until ADR 0063 removed it):

- **an empty database of its own** (`CREATE DATABASE` on the shared server), migrated by the
  context's own Flyway exactly as before, and dropped when the context closes;
- the shared LGTM stack, which holds nothing any test asserts on.

Redis stays a container per context: it starts in 0.3 s, and the rate limiter takes its database
index from `spring.data.redis.database` rather than the connection details, so a shared server
could not keep two contexts' buckets apart.

Isolation is unchanged. No test reads another database's rows, and advisory locks are
database-scoped. The `pg_locks`/`pg_stat_activity` probes are server-wide views, but each looks
only for backends blocked by its own test's transactions (by pid, by `current_database()`, or on
an advisory key only that test contends), and tests in one JVM run one at a time.

Saved **4.05 min**: container starts fell from 111 to 46 (42 of them the sub-second Redis), and
context boots from 539 s to 327 s - more than the container time alone, because the runner no
longer carries a score of idle servers.

### 2. One ArchUnit import per test JVM

Seven rule classes imported `com.finaxis.platform` in a property initializer, and JUnit creates a
test instance per method, so a run re-read every production class file 67 times, about 2.5 s each.
They all asked for exactly the same set, and `JavaClasses` is immutable, so `ProductionClasses.all`
imports it once. `PermissionFreeReadRuleTests` went from 88 s to 5 s. Saved **2.17 min**.

### 3. Two test JVMs

`maxParallelForks` defaulted to two on the CI runner (three since the second round;
`-PtestForks=N` overrides; 1 restores a single JVM); it is sized to the machine, see "Smaller
runners" below. Each fork has its own
context cache and its own shared servers, so forks never see each other's data. The cost is that a
context used by classes in both forks boots in both (68 boots instead of 63), and that the boots
are slower on a busy CPU. Three forks were measured too:

| Forks | Test phase |
|---|---|
| 1 | 14.26 min |
| 2 | 10.18 min |
| 3 | 9.72 min |

Three forks saved another 0.46 min, within run-to-run noise, with the CPU saturated: the mean
context boot rose from 7.6 s to 11.5 s and the summed class time from 19.4 to 25.8 min. Two keep
headroom for the race tests that wait on real timing.

Spreading classes over two JVMs changes which class runs after which, and that exposed two
pre-existing order dependencies, both reproducible in a single JVM by running the same classes in
the same order:

- `AuthFlowIntegrationTests` reset the shared seed before each test but not after, so the class
  that followed it inherited `local.admin` suspended, deprovisioned or stripped of its profile
  grant. In one JVM the next class happened to repair it. It now restores the seed after each test
  too.
- `AccountingQueryPlanTests`' volume fixture left the order of each journal's four lines to the
  planner, which emitted them journal-major or leg-major depending on the statistics autovacuum had
  gathered, so Q2's cost moved between 559 and 1,030 blocks with the classes that ran before it
  (budget 900). The fixture now writes a journal's lines together, as the posting engine does; Q2
  costs 289 blocks every time and every other budget is equally stable.

Saved **4.08 min**.

### 4. Pulling test images while the build compiles (CI only)

Testcontainers pulled the images lazily, inside `:test`. A CI runner starts with none of them, so
every run paid for those pulls on the critical path. The workflow now pulls the images listed in
`TestContainerImages.kt` in the background right after checkout, so the downloads overlap Java and
Gradle setup, compilation and static analysis, about two and a half minutes before `:test` starts.

Measured locally with the images removed, as on a fresh runner, the suite took 11.22 min of test
phase against 9.47 and 10.18 min with them present: each fork blocked on pulls for 50 to 72 s (the
LGTM image 26 to 52 s, PostgreSQL about 10 s, Redis, RabbitMQ and GreenMail a few seconds each).
That is the time the pre-pull takes off `:test` when it finishes first.

### 5. Test shards on CI (CI only)

After steps 1 to 4 the job was about two minutes of setup, compilation and static analysis, then
7.5 to 9 minutes of `:test`, and that test phase does not keep the runner busy. A local run with
every process's CPU sampled used 67% of the four CPUs on average, and from the sixth minute on
only 1.6 to 2.5 of them, while each test JVM mostly waited: on JobRunr polls and retry back-offs,
on awaits, on PostgreSQL. The test JVMs took 74% of the CPU used, PostgreSQL 12%, Gradle and the
system 10%, and the LGTM stack under 2%, so there was no busy neighbour left to remove. A third
fork would soak up some of the idle time, but a fork needs about 4 GB with its own servers, so the
fork count is sized to memory ("Smaller runners"); a 16 GB runner held two until the second round.

So the workflow runs the suite on four runners at once, as six jobs:

- `Tests (1/4)` to `Tests (4/4)` run `./gradlew test -PtestShard=i/4`. A class belongs to the
  shard its top-level class name hashes to, so the split needs no list to maintain, a nested class
  always runs with its outer class, and every class runs in exactly one shard. The count went from three
  to four when the slowest of three reached the 30-minute job timeout. As first measured, over
  three: 123, 150 and 133 classes, about 37%, 32% and 31% of the suite's time. The shard count is the matrix's length.
- `Static Analysis` runs everything else `check` runs (`check -x test`) and `bootJar`.
- `Quality Gate` runs after the others and **fails unless each of them succeeded**; GitHub reports
  a job skipped after a failure as a success, so this is the check to require. It then requires
  one data file per shard and runs the same two coverage rules, and the report, over the shards'
  merged JaCoCo data (`-PshardCoverage=<dir>`). The classes they are measured against are the ones
  a shard ran, copied from it rather than compiled again, because JaCoCo matches execution data to
  classes by a checksum of their bytecode. An empty data or class set fails the task instead of
  passing a rule over nothing.

Locally nothing changes: `qualityGate` still runs everything in one invocation.

Checked locally, on the same 4-CPU machine:

- Split three ways the shards ran 123, 150 and 133 classes (1,164, 1,229 and 1,193 tests), and
  split two ways 201 and 205 classes (1,780 and 1,806 tests): disjoint each time, and together
  exactly the 406 classes and 3,586 tests of an unsharded run.
- The two-way merged report equals an unsharded run's line for line: 1,043 classes, the same
  covered and missed lines, branches and instructions, so both coverage rules judge exactly what
  they judged. A merge of n shards is the same union of the same probes.
- With no execution data, or data but no classes, the three coverage tasks fail. JaCoCo on its own
  *skips* a task whose data is missing, which a build reports as success, so merge mode overrides
  that.

| Split | Test phase per shard | Slowest |
|---|---|---|
| None | 10.24 to 10.48 min | 10.48 min |
| Two shards | 7.13 and 5.58 min | 7.13 min |
| Three shards | 5.46, 4.63 and 4.86 min | 5.46 min |

Not a clean division: every shard pays its forks' start-up (the first context boot is about 50 s)
and boots the contexts its own classes need (two-way, 38 and 36 of the 68), and every shard job
pays about two minutes of Gradle start and test compilation before its first test. Two shards
were tried on CI first; on a slow runner they left the check above ten minutes (see "Results on
CI"), so three. The cost is runner time: each extra job pays its own setup, which standard runners
give a public repository for free.

## Results on CI

The same `ubuntu-latest` runner as the benchmark, one run per branch of the stack:

| Branch | Quality Gate job | `:test` |
|---|---|---|
| Baseline | 20.6 min (mean of 20) | 17.50 min (mean of 10) |
| R1 shared servers | 15.7 min | 13.50 min |
| R2 + one ArchUnit import | 16.2 min | 13.41 min |
| R3 + two test JVMs | 11.5 min | 8.89 min |
| R4 + image pre-pull (two runs) | 12.4 and 14.4 min | 9.61 and 11.16 min |

`:test` is read from the job log, from `> Task :testClasses` to `> Task :check`. Across the ten
baseline runs it varied from 14.8 to 19.6 min (standard deviation 1.95 min), and the two runs of the
identical R4 commit differed by 1.5 min, so one run per branch cannot resolve a step of a minute or
two: on CI the ArchUnit step and the pre-pull both fall inside that spread, and their savings above
come from the controlled local runs. The three CI runs with two test JVMs (R3 once, R4 twice) took
11.5, 12.4 and 14.4 min for the job, a mean of **12.7 min against the benchmark's 20.6 (-38%)**,
and 8.89, 9.61 and 11.16 min for `:test`, a mean of **9.89 min against 17.50 (-43%)**.

The test shards of step 5 were measured in pairs instead, because the runner pool was slow that
day: the unsharded job took 14.6 to 15.6 min, against 9.6 and 11.8 min that morning. Each
sharded run but the first started within seconds of an unsharded one, and the time is from the
run's start to the end of its `Quality Gate` job, which is when the check reports:

| Started (UTC) | Unsharded job | Two shards | Three shards |
|---|---|---|---|
| 08:48 | | 11.2 min | |
| 09:03 | 14.6 min | 11.3 min | |
| 09:28 | 14.8 min | | 10.3 min |
| 12:51 | 15.6 min | | 10.8 min |

Three shards took **4.5 and 4.8 min (about 31%) off the unsharded job started with them**. In
each three-shard run the first shard finished last, 1.3 to 2.1 min after the other two: its
classes hold 37% of the suite's time, and each shard pays about two minutes of Gradle start and
test compilation before its first test plus about 50 s for its forks' first context.

## Smaller runners

A private repository's standard GitHub runner has 2 vCPUs and 7 to 8 GB instead of 4 and 16. That
was simulated by confining the Gradle daemon, the test JVMs and every Docker container (through
`dockerd --cgroup-parent`) to one cgroup of 2 CPUs and 8 GB, with the images already pulled:

| Configuration | Test phase | `./gradlew test` | Outcome |
|---|---|---|---|
| Before R1 | 22.61 min | 23m40s | green, at the 8 GB ceiling throughout |
| Two forks (R3's fixed default) | | failed at 13m38s | a test JVM killed for lack of memory |
| One fork | 16.15 min | 16m58s | green, peak 6.8 GB |

Two forks needed about 8.1 GB: each test JVM about 2.7 GB (a 2 GB heap plus metaspace), and each
fork's own PostgreSQL (279 backends between them, one per pooled connection of every cached
context), RabbitMQ (since removed) and LGTM about 1 GB more. So the default number of forks is sized to the
machine: at that time half the cores, at most one per 4 GB after 2 GB for Gradle and the OS, at most
four, at least one: two on the 4-vCPU, 16 GB CI runner, and one on a 2-vCPU runner. (The second
round made it three for every four cores: three, and still one on a 2-vCPU runner.)
Compilation and static analysis before `:test` took 4.0 min there from clean against 3.0 min on
4 cores, so a Quality Gate job on a 2-vCPU runner would take about 20 to 21 min, against about 28
before R1. With the test shards of step 5, each 2-vCPU runner would run one fork over about a
third of the suite instead (an estimate, not simulated).

## The second round

Measured in December 2026 on the same machine shape (4 CPUs, 15 GB, no swap), one full
`./gradlew test` per row, with nothing else running.

| Run | Classes, tests | Test phase | Outcome |
|---|---|---|---|
| Baseline (`d157449`) | 910, 7,717 | 31.16 min | green |
| S1 one-statement digest | | | a test JVM killed for lack of memory |
| S1 + context cache of 6 | 910, 7,717 | 18.48 min | green, about 150 MB of memory left |
| + S2, S3, cache of 8 | 910, 7,717 | 17.48 min | green, 1.5 GB left |
| Three forks, without S4 | | stopped at 11.5 min | 0.3 GB left |
| **+ S4, cache of 6, three forks** | **928, 7,797** | **14.48 min** | **green, 2.7 GB left** |
| + S5, cache of 8, inside `qualityGate` | 934, 7,861 | 15.30 min | green, 1.0 GB left |

**31.16 to about 15 min (-51 to -54%)**, with no test removed, skipped or weakened, although the last
row also runs the 24 classes and 144 tests `main` had gained by then. The last two rows differ by no
more than run-to-run noise: the last one follows static analysis in the same build, on more tests.
Its memory is measured against the 13.35 GB limit of the machine's container, which is stricter than
the rows above. The whole gate took 22 min.

Where the baseline's 48.7 min of summed class time (two forks) went:

| Class or bucket | Time | Why |
|---|---|---|
| 131 context boots | 928 s | 20 to 26 s each while memory was short, 6 to 7 s otherwise |
| `TenantSegregationSuiteTests` | 748 s | the tenant digest, S1; one fork idled 12.5 min waiting for it |
| `ModulithArchitectureTest` | 188 s | Mockito in `Object.equals`, S3 |
| First context of each fork | 57 s each | class loading, and 22 s of Modulith verification |
| JobRunr retry and pipeline tests | 20 to 70 s a class | real polls and back-offs, left alone |

- **S1, the digest in one statement.** The segregation suite digests every tenant table before and
  after each request. `TenantDataDigest` sent one statement per table, each on a new connection; it
  now sends one `UNION ALL` over the same tables with the same digest, at the same points. The class
  went from 748 s to 48 to 98 s.
- **S2, memory.** Spring keeps up to 32 contexts, and most serve one class; the cap is now 8
  (`src/test/resources/spring.properties`; 6 since #572, when the application had grown enough for a
  test JVM to run out of its 2 GB twice). Evicted contexts still did not go away: Spring Boot's
  static `DataSourcePoolMetrics` cache holds them by soft references, which the JVM keeps for a
  second per free megabyte, minutes here. `-XX:SoftRefLRUPolicyMSPerMB=10` frees them. The shared
  ArchUnit import is held softly for the same reason. G1's concurrent marking also took most of a
  core per JVM over so full a heap, so the test JVMs use the parallel collector.
- **S3, the module documentation in a JVM of its own.** Once a test has mocked a class, Mockito's
  inline mock maker adds a map lookup to every `Object.equals`, and the Documenter compares classes
  millions of times: 188 to 308 s, against about 20 in a fresh JVM. The test starts one and asserts
  the same files.
- **S4, room for a third fork.** Test JVMs run with `MALLOC_ARENA_MAX=2`, and the Gradle and Kotlin
  daemons compact their heaps when idle (`gradle.properties`): after a compilation and static
  analysis they fell from 3.5 and 2.3 GB to about 1.4 and 0.7 GB, instead of keeping it while the
  tests run. The Kotlin daemon needs G1 selected for that; its default is the parallel collector.

- **S5, fewer contexts.** An audit of the 511 classes that load the application found 71
  configurations; 428 classes already share two of them, and most of the others exist because their
  setting is what they test. Seven classes that differed from a sibling only by
  `@AutoConfigureMockMvc` now share its context. The cache went back from 6 to 8, because with
  three forks a cap of 6 closed shared contexts that were needed again. Boots of
  the plain shared context fell from 10 to 5, of the one with MockMvc from 8 to 3 and of the
  segregation one from 6 to 3. S5 saves boots and their CPU; its effect on the test phase is within
  the noise.

A full gate run also exposed one timing race: the OTLP conformance test recorded a metric exemplar
once, and Micrometer offers it to a single one-second publish, so on a busy machine a delayed
publish lost it for good. The test now records again while it waits.

The test heap is 2.5 GB since #573. The model of the code that the ArchUnit rules share takes about
1 GB of live heap while a rule class runs, so with six contexts beside it a test JVM ran out of 2 GB
on CI. Three forks need about 1.5 GB more at most, which the runs above leave free.

Since #592 the old generation is four fifths of that heap (`-XX:NewRatio=4`), not two thirds. The
deposits module made the code model and every context larger, and test JVMs on CI collected back to
back until one gave up with `GC overhead limit exceeded`. Shard 2 of 4, on a 16 GB machine:

| Heap | Old generation | Forks | Most full collections in a JVM | Least memory left | Time |
|---|---|---|---|---|---|
| 2.5 GB | two thirds | 2 | 46 (72 s) when stopped after 14 minutes | not reached | stopped |
| 3 GB | two thirds | 3 | 11 (17 s) | 0.5 GB | 17 m 46 s |
| 2.5 GB | four fifths | 3 | 15 (24 s) | 2.1 GB | 16 m 3 s |

A larger heap works too, but leaves three forks on the CI runner too little memory.

Lending (#603) made both larger again, and a test JVM of shard 2 ran out of heap on CI. Its
garbage-collection log, taken on a 16 GB machine, showed where: up to 2,227 MB were live, in ten full
collections back to back, exactly while the `segregation` classes ran. They loaded the code model
late, beside six full contexts, and only to read the names of the classes. They now read the names
from the class files (`ProductionClasses.names`, `mentioning`), and only the `architecture` package,
which runs early, loads the model. In that part of the run at most 1,776 MB are now live.

The parallel collector on its own is not safe here: with a cache of 10 and without the soft-reference
setting, both test JVMs spent the run in back-to-back full collections. Change these together.

## The third round

Measured in December 2026 on one 4-CPU machine, three forks, 934 classes and 7,861 tests, Java
Flight Recorder attached to both runs. The machine is slower than that of the second round, so
compare these rows only with each other.

| Run | Test phase | CPU used | Summed context boots |
|---|---|---|---|
| Before | 19.02 min | 3,788 s | 1,429 s |
| **S6 and S7** | **16.33 min (-14%)** | **3,007 s** | **1,044 s** |

- **S6, a patient C2.** The optimising compiler took half of the test JVMs' CPU time. Its `Tier4`
  thresholds are now 20 to 130 times the defaults, so it compiles only what is really hot, and the
  code cache is 512 MB, because a full one forces full collections. On a quarter of the suite the
  default thresholds took 6.64 min, 6 times higher ones 6.16, 20 times 5.83 and 6.23 (two runs), and
  the chosen ones 5.58; run-to-run noise is about 7%.
- **S7, no `/actuator/modulith` endpoint in tests.** It described every module again in each context
  that started it, and `management.endpoints.web.exposure` does not expose it. The test
  `application.yaml` excludes its auto-configuration; module verification and tracing stay on.

## The tenant-segregation context

The tenant-segregation suite (`segregation`, #514) runs in one context of its own, with its own
database, shared by its classes through `SegregationTestConfiguration`. That is one more context,
with one more Flyway-migrated database, in each test JVM that runs the suite. The classes are
spread over the CI shards by the hash of their class name, like every other class. The figures of
the last #514 run are in `docs/database/regulatory-erd.md`, "As built (#514)", "Results recorded by
the sweep" (the one home for them: the package's test count, its wall time and the full run's). The
report it writes is described in `docs/operations/country-deployments.md`, section 9.

## Considered and not done

- **A pre-migrated template database.** Flyway costs 19 s a run, and skipping it would stop the
  application's own Flyway from migrating an empty database in any context.
- **Turning off Spring Modulith's runtime verification in tests.** It costs about 19 s once per JVM
  (Modulith caches it); it is a production fail-fast check and feeds the observability support.
- **Shortening the JobRunr waits.** Those tests deliberately run the real background server and its
  retry timing; tightening them trades minutes for flakiness.
- **JUnit's in-JVM parallel execution.** Classes sharing a context also share a database, and many
  tests reset shared seed rows; running them concurrently would need every such test rewritten.
- **The C1 compiler only (`-XX:TieredStopAtLevel=1`).** Measured: 13.80 min of test phase against
  10.48, context boots 11.8 s instead of 8.0. The suite runs long enough for C2 to pay for itself.
  Measured again in the second round on the accounting and architecture tests: 9.80 min against 6.73.
  And in the third, on a quarter of the suite: 6.78 min against 6.64. Delaying C2 (S6) is what pays.
- **Switching off the Micrometer annotation aspects** (`management.observations.annotations`), which
  no code uses. Its effect was within the noise, and tests would differ from production.
- **Restricting the JaCoCo agent to `com.finaxis.*`.** Measured: no change in test phase.
- **Sharing one LGTM stack between forks.** It used under 2% of the CPU of a sampled run.
- **Merging contexts.** The 58 distinct context keys are deliberate: properties, mocks, `@Import`s
  or `@DirtiesContext` that a test's assertions depend on. The two that look identical
  (`BootstrapKeycloakRetryIntegrationTests`, `KeycloakProvisioningRetryIntegrationTests`) are each
  discarded after their class (`@DirtiesContext`), which keeps their JobRunr servers and jobs apart.
- **Building `AccountingQueryPlanTests`' 50,000-journal fixture faster.** Its minute is PostgreSQL
  maintaining the real indexes; loading first and indexing after would change the block counts
  the test budgets.

## Keeping it fast

- Never declare a PostgreSQL or LGTM container as a `@Bean`: import `PostgresTestConfiguration`,
  or `TestcontainersConfiguration` for a test that needs the outbox dispatched.
  A new backing service follows `SharedTestContainers`' pattern: one server per JVM, one isolated
  namespace per context.
- An ArchUnit rule over production code uses `ProductionClasses.all`, not its own importer.
- `docs/` is an input of every test task (`tasks.withType<Test>` in `build.gradle.kts`), so a test
  that reads the documentation re-runs on a doc change; an unchanged `docs/` leaves it UP-TO-DATE.
- A test that computes over many classes or rows for more than a few seconds must not share a JVM with
  mocks: Mockito slows every `Object.equals` once anything is mocked (S3).
- Keep evicted contexts collectable: no static field of a test may hold a context or its beans.
- Every distinct `@Import`, `properties`, `@MockitoBean` or `@DynamicPropertySource` combination is
  a context boot (about 5 s, once per fork). Reuse an existing combination where the test allows.
- A test that changes shared seed rows restores them after itself as well as before. Which class
  runs next depends on how the classes are spread over the forks, and that changes whenever a class
  is added.
- To compare runs, read the JUnit XML in `build/test-results/test`: each `TEST-*.xml` has the class
  start time and duration, and Spring's `Started ... in N seconds` line marks a context boot.

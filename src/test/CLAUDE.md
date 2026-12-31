# Writing and Running Tests

How to write and run tests in this project without making the suite slow or flaky. The rules come
from measurements in `docs/development/test-performance.md`; the root `CLAUDE.md` ("Testing") says
what must be tested.

A full run is about 930 classes on three JVMs. Context boots and a few heavy classes decide its
length, so check those two things first.

## Choose the cheapest test that proves the behaviour

1. **No Spring:** domain rules, policies, mappers, validators, services with fakes. Milliseconds.
2. **A shared Spring context:** SQL, transactions, security, wiring, routes.
3. **A context of its own:** only when the setting or replaced bean is what the test is about.
   About 6 to 10 s for every JVM that needs it.

Do not start Spring to test logic that a constructor call can reach.

## Reuse a Spring context

Spring caches a context by its exact configuration. Any difference in `@Import`, `properties`,
`@TestPropertySource`, `@ActiveProfiles`, `@MockitoBean`/`@MockitoSpyBean`,
`@DynamicPropertySource`, `webEnvironment` or `@AutoConfigureMockMvc` boots another one. Use a
shared configuration:

| Need | Annotations |
|---|---|
| Services, SQL | `@Import(PostgresTestConfiguration::class) @SpringBootTest` |
| Routes | the same, plus `@AutoConfigureMockMvc` |
| The outbox dispatched, SMTP | `TestcontainersConfiguration` instead |
| Tenant segregation | `@SegregationTest` |

- **Match a sibling exactly.** If another class already imports the test configuration you need,
  copy its annotations, `@AutoConfigureMockMvc` included even if you make no request.
- **Before `@MockitoBean`,** try a fake in a unit test, or real data that causes the condition. If
  you need the mock, declare it as a sibling does: the field name is part of the key, and a
  class-level `types = [...]` is not equal to a field.
- **Before a property override,** see whether the value can be passed to the class under test.
- **`@DirtiesContext` is for tests that leave a running job server or broken beans behind.** For
  data, restore the rows instead.
- **Never hold a context or a bean in a static field** or an `object`: it stays in memory after the
  context is closed. The cache keeps 6 per JVM (`src/test/resources/spring.properties`).

## Containers and data

- Never declare a PostgreSQL or LGTM container as a `@Bean`. Import the configurations above; a new
  backing service follows `SharedTestContainers`: one server per JVM, one namespace per context.
- Classes share a database within a context. Create your own tenant and unique identifiers
  (`uuidV7()`), narrow every assertion to them, and never assert on whole-table counts.
- Restore shared seed rows **after** the test as well as before. Which class runs next changes
  whenever a class is added.

## Keep loops cheap

- **Do not send one statement per table, row or route when one statement answers.** The tenant
  digest did, inside a loop over every route, and took 12 minutes; one `UNION ALL` takes one.
- `ownerDsl` opens a new connection for every statement. Batch its reads and compute anything that
  cannot change, such as table and column lists, once.
- An ArchUnit rule over production code reads `ProductionClasses.all`; it never imports the
  classes itself. That model takes about 1 GB, so only a class in the `architecture` package
  uses it: that package runs early. Elsewhere use `ProductionClasses.names` or `mentioning`.
- **Heavy computation does not share a JVM with mocks.** Once any test has mocked a class, Mockito
  slows every `Object.equals` in that JVM. A 20 s job took 5 minutes. Start a separate process, as
  `ModulithArchitectureTest` does for the module documentation.

## Waiting and timing

Three JVMs share four cores, so any thread can stall for a second or more.

- Never use a fixed `Thread.sleep` to wait for a result. Poll for the condition with Awaitility,
  with a short interval and a generous timeout.
- A timeout is there to fail a broken test, not to measure speed. Do not assert that something is
  fast unless speed is the requirement.
- **If a signal can be missed, produce it again while waiting.** The OTLP conformance test recorded
  a metric exemplar once; when a busy machine missed that one publish, it never came.
- In a race test, prove that the other side is blocked (`pg_locks`, a latch) instead of sleeping.
- Do not shorten JobRunr's poll or retry times to save seconds. Those tests check the real timing.

## Run tests

- **While working, run only what you touched:** `./gradlew test --tests '<pattern>'`, plus
  `--tests '*RuleTests'` when you change structure. Run the full suite once, in
  `./gradlew qualityGate`, before the push.
- **Run one Gradle build at a time** in a checkout and on a 16 GB machine. A full run uses three
  test JVMs of about 3 GB each plus their containers.
- `-PtestForks=1` gives one JVM, to debug an order-dependent failure or to save memory. The default
  is sized to the machine.
- Do not change the test JVM flags, the cache size or the daemon settings one at a time. They depend
  on each other; measure a full run and record it in `docs/development/test-performance.md`.
- A test JVM that ends with exit code 137 was killed for lack of memory. The missing results are not
  failures to fix in the tests; free memory or use fewer forks.
- **Never skip, disable or loosen a test to make a run faster or green.** Find the cause first.

## Before you finish

- Does the class reuse an existing context? If not, can you say why in one sentence?
- Does it pass alone, and together with the other classes of its context?
- Did a class grow past about 20 s? Read `build/test-results/test/TEST-*.xml` for the time and
  Spring's `Started ... in N seconds` for the boot, and find out what it is waiting for.

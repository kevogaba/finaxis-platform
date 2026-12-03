# Static Analysis And Architecture Gates

This project enforces strict quality gates early so the rules are cheap to keep clean.
The build is Kotlin-first, but the toolchain is ready for future Java source.

## Repository Setup

- Gradle is a single-project Kotlin DSL build.
- Java toolchain is Java 25.
- Kotlin is 2.4.10.
- Spring Boot is 4.1.0.
- Spring Modulith is managed by the existing Spring Modulith BOM.

Versions are centralized in `gradle/libs.versions.toml`.

## Tool Ownership

- Spotless formats Kotlin, Gradle Kotlin DSL, Java, Markdown, YAML, and XML.
- ktlint runs through Spotless for Kotlin and Gradle Kotlin DSL formatting checks.
- Detekt analyzes Kotlin code smells, complexity, exceptions, KDoc, and bug risks.
- Checkstyle enforces Java style, naming, import, line-length, and JavaDoc rules.
- PMD analyzes Java source-level maintainability and best-practice issues.
- SpotBugs analyzes Java bytecode for high-confidence bug patterns.
- Error Prone runs as a `javac` plugin for Java compilation only.
- ArchUnit enforces project-specific hexagonal package boundaries.
- Spring Modulith verifies Spring application module boundaries.

Java-only tools are intentionally scoped to Java source and Java class output. They do
not scan Kotlin source as Java. SpotBugs is skipped until Java class files exist.

## Line Length

The project standard is 100 characters.

- Kotlin and Gradle Kotlin DSL: `.editorconfig`, ktlint, and Detekt.
- Java: Checkstyle and Spotless Java formatting.
- YAML, Markdown, XML, and related text: `.editorconfig` and Spotless hygiene.

Spotless is the primary formatter. Detekt and Checkstyle enforce the rule after
formatting so long lines do not slip through.

## Commands

Format code:

```bash
./gradlew spotlessApply
```

Run the organized static-analysis command:

```bash
./gradlew staticAnalysis
```

Run the complete local quality gate:

```bash
./gradlew qualityGate
```

Useful individual checks:

```bash
./gradlew spotlessCheck
./gradlew ktlintCheck
./gradlew detekt
./gradlew checkstyleMain checkstyleTest
./gradlew pmdMain pmdTest
./gradlew spotbugsMain spotbugsTest
./gradlew test
./gradlew check
```

`./gradlew test` runs the ArchUnit and Spring Modulith architecture tests.
`./gradlew check` depends on `staticAnalysis`, so CI gets the same quality gates. CI runs
`qualityGate`'s parts as parallel jobs - static analysis and `bootJar`, the tests split over three
runners, then the coverage rules over every runner's merged data - see
`docs/development/test-performance.md` ("Test shards on CI").

## Reports

Reports use standard Gradle report locations:

- Detekt: `build/reports/detekt/`
- Checkstyle: `build/reports/checkstyle/`
- PMD: `build/reports/pmd/`
- SpotBugs: `build/reports/spotbugs/`
- Tests and architecture tests: `build/reports/tests/test/`
- JaCoCo: `build/reports/jacoco/test/html/`

JaCoCo reports all production classes, including generated jOOQ metadata, but its enforced 95% IAM
line-coverage rule is deliberately scoped to the IAM implementation. This is the established
regression contract for authorization behavior; generated records and framework wiring are not
misrepresented as unit-testable business behavior. The current IAM suite measures 97% under the
Kotlin/JVM line map. New business modules should add similarly explicit, narrow coverage rules as
they become stable public contracts.

The `accounting` module now carries its own 95% line-coverage floor, enforced by
`jacocoAccountingCoverageVerification` and measured at 96% across the Phase E read models. It is a
**second task** rather than a second rule on the IAM one: a JaCoCo `BUNDLE` rule is named after the
project, so it cannot be scoped by package, and the only way to hold two modules to two floors is
two verifications over two sets of class directories.

The rule exists because it earned its place rather than as a target. Issue #50's
`StatementWindowPolicy` shipped with documentation promising it validated every statement request,
and nothing called it — the guard was unreachable, and an implementation trusting the promise would
have applied an unbounded `LIMIT`. What surfaced it was the package sitting at 84% while the module
sat at 96%: a floor per module is what keeps the newest code from being the weakest thing in it
while the aggregate still passes.

**A coverage rule that cannot fail is worse than none**, because it reads as assurance. This one was
verified in both directions before it shipped: raised to 99% it fails and reports the true ratio;
restored to 95% it passes. The first attempt passed at 99% — it had been pointed at
`jacocoTestReport`'s `classDirectories`, which by then held individual class *files* rather than
directories, so `fileTree()` of each yielded nothing and the rule measured an empty set.

### Accounting package-level floor and exemption policy

A module-wide `BUNDLE` rule computes one ratio across every included class, so a thin package can
be diluted by a healthy module average and stay invisible to the gate. That is exactly what let
`StatementWindowPolicy` ship unreachable during the #136 review: the package sat at 84% while the
module sat at 96%, and only reading the per-package HTML report caught it, not the gate. Issue
#143 closes that gap with a **second `rule { }` block** inside the same
`jacocoAccountingCoverageVerification` task's `violationRules`, scoped `element = "PACKAGE"`. One
task, two rules: the `BUNDLE` rule above still holds the module average, and the `PACKAGE` rule
now holds every package inside it to its own floor, so a new package cannot hide behind an old
one's history.

The `PACKAGE` rule's `includes` needs two entries, not one:
`["com.finaxis.platform.accounting", "com.finaxis.platform.accounting.*"]`. JaCoCo's
`WildcardMatcher` requires the literal `.` immediately before a trailing `*`, so
`"com.finaxis.platform.accounting.*"` alone matches every sub-package but never the bare
`com.finaxis.platform.accounting` package itself — and that top-level package holds real,
populated files. Dropping the bare entry silently exempts everything directly in it from the
floor while still claiming to enforce one.

The `PACKAGE` rule's minimum is **0.90**, set from a measurement (#369) and no longer a
placeholder. With the minimum temporarily at 1.00, a full test run made Gradle print every package
below it: `application.subledger` 0.90 (72 of 80 lines), `application.rules` 0.92, `config` and
`application` 0.94, `application.reporting` 0.96, `application.balances` 0.97, the persistence
adapter, `application.ledger`, `application.reconciliation` and `domain` 0.98, `application.manual`
0.99, and every other package 1.00 (the module's `BUNDLE` ratio is about 0.97). The floor is the
lowest package's own ratio. It was verified in both directions on that data: at 0.91 the task
fails, naming `application.subledger` at 0.90 and nothing else, and at 0.90 it passes. It leaves no
slack for the package it names, by design: an added line the tests do not reach in
`application.subledger` fails the gate, so the floor rises as that package improves. Lowering it
(for example to 0.85) is the owner's deliberate, recorded decision, never a way to land a change
without one.

To re-measure, set the minimum to `1.00` temporarily and run
`./gradlew jacocoAccountingCoverageVerification`: every package below 100% is reported with its
ratio (to two places). The task depends on `test`, so it runs the whole suite; to re-check a floor
against data you already have, copy `build/jacoco/test.exec` and the main classes (`build/classes`
without `kotlin/test`) into a scratch directory laid out as the CI merge expects (`*.exec` at the
top, `classes/java/main`, `classes/kotlin/main`) and pass `-PshardCoverage=<directory>`. Gradle's
two-decimal print is the authority; a hand-rolled JaCoCo analysis differed from it by up to a
point or two in some packages (it counted a different set of classes), so the one number to
trust across tools is the minimum, 72 of 80.

A package earns a listed exemption — in that same rule's `excludes` — only when it holds
exclusively data classes, sealed hierarchies, or other value objects with **no executable branch
worth covering**. A package that resolves context, validates input, or raises an error on an
invalid state does not qualify, however small it is; that is exactly the behavior a floor exists to
catch. The exemption list lives nowhere else — not in a second doc, not as a suppression comment
elsewhere — so there is one place to audit it.

**This list must be re-reviewed whenever a new package is added under
`com.finaxis.platform.accounting`.** Adding a package and leaving it off both the floor's
denominator and the exemption list is not a neutral default: an unreviewed package either fails
the gate it was never checked against, or silently rides on an exemption it never earned. Treat
that review as part of the change that adds the package, not a follow-up.

## Suppressions

Prefer fixing code over suppressing rules.

Allowed suppressions must be narrow and documented near the suppressed code or in the
tool configuration. Do not suppress broad rule categories unless there is a staged
rollout note explaining why.

Use this order:

1. Refactor or simplify the code.
2. Tune a noisy rule only when it creates false positives for the project style.
3. Add a narrow suppression or exclusion with a TODO and reason.

## Architecture Rules

ArchUnit rules live under `src/test/kotlin/com/finaxis/platform/architecture`.
They currently enforce:

- inbound adapters do not depend on persistence adapters
- domain does not depend on adapters or configuration
- application code does not depend on inbound adapters
- persistence adapters do not depend on inbound adapters
- top-level application packages are cycle-free

Spring Modulith verification uses `ApplicationModules.of(PlatformApplication::class.java)`.
It complements ArchUnit by validating Spring module exposure and module dependencies.

When adding a new module, keep public APIs in the module package or explicitly model the
module boundary before depending on internals from another module.

## Compatibility Notes

Detekt uses the `dev.detekt` 2.x alpha line because Kotlin 2.4.10 is newer than
Detekt 1.23.x support.

Java compilation runs with `-Xlint:all -Werror`, but only for hand-written sources. Spring
AOT generates the `aot` and `aotTest` source sets during a native or image build, and that
generated code inherits raw-type and unchecked warnings from the framework signatures it
calls. `compileAotJava` and `compileAotTestJava` therefore compile with `-Xlint:none` and
without Error Prone; the project cannot edit those files, so failing the build on their
warnings only blocks the native image. See
[Native image deployment](../operations/native-image-deployment.md).

The Checkstyle, PMD and SpotBugs plugins add a task per source set, which gives the AOT source
sets their own - `checkstyleAot`, `pmdAot`, `spotbugsAot` and their `aotTest` counterparts.
Those grade the same generated code and are disabled for the same reason; `checkstyleAot`
alone reports thousands of violations, which would fail `check` for anyone who has run a
native build. Analysis of hand-written sources is unchanged.

For the same reason `compileAotJava` follows `processAot` rather than running independently.
Gradle does not clean the output of a task it skipped, so a build with AOT off would otherwise
compile - and `bootJar` would package - whatever the last AOT-enabled build generated. The two
image variants produce different bean definitions, so that is a real failure rather than a
tidiness point.

Error Prone is configured only for `JavaCompile` tasks. Current Error Prone versions
require a modern JDK to run; this project compiles with Java 25, so the setup is
compatible. If Error Prone later lags a new JDK release, keep the plugin configured
but document the temporary limitation instead of silently removing it.

Checkstyle, PMD, SpotBugs, and Error Prone may show `NO-SOURCE` or `SKIPPED` while the
repository has no Java source. That is expected and keeps Kotlin-only builds clean.

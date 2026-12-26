package com.finaxis.platform.architecture

import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.tngtech.archunit.core.domain.JavaAnnotation
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.domain.JavaEnumConstant
import com.tngtech.archunit.core.domain.JavaMethod
import com.tngtech.archunit.core.domain.JavaModifier
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Boundary rules for the accounting kernel.
 *
 * Accounting owns the general ledger. Product modules reach it only through the documented posting
 * API, and accounting never reaches into the identity or lifecycle modules — it declares ports and
 * those modules supply the adapters, so the dependency points at accounting and close-of-business
 * can call into it later without a cycle.
 *
 * See `docs/architecture/accounting-foundation.md` and
 * `docs/adr/0020-immutable-ledger-and-reversal-only-correction.md`.
 */
class AccountingBoundaryRuleTests {
    private val productionClasses: JavaClasses = ProductionClasses.all

    @Test
    fun `accounting code never uses binary floating point`() {
        // ADR 0019 bans binary floating point in accounting. Double and Float cannot represent
        // most decimal fractions exactly, so a rounding rule stated in the ADR would be violated
        // by the arithmetic itself before any rounding code ran.
        //
        // This scans source rather than bytecode, and that is the whole point. The first version
        // of this rule was an ArchUnit dependency check on java.lang.Double and java.lang.Float —
        // which a non-null Kotlin `Double` never touches, because it compiles to the JVM primitive
        // `double`. The rule was green against exactly the code it was written to forbid.
        val offenders =
            accountingSourceFiles()
                .flatMap { file ->
                    file
                        .readLines()
                        .withIndex()
                        .filter { (_, line) -> declaresFloatingPoint(line) }
                        .map { (index, line) -> "${file.name}:${index + 1} ${line.trim()}" }
                }.toList()

        assertEquals(
            emptyList(),
            offenders,
            "money is NUMERIC end to end; binary floating point cannot represent decimal " +
                "fractions exactly, so it is banned in accounting code (ADR 0019): $offenders",
        )
    }

    private fun declaresFloatingPoint(line: String): Boolean {
        val code = line.substringBefore("//").trim()
        if (code.startsWith("*") || code.startsWith("/*")) {
            return false
        }
        return FLOATING_POINT.containsMatchIn(code)
    }

    @Test
    fun `no module outside accounting depends on accounting adapters or configuration`() {
        noClasses()
            .that()
            .resideOutsideOfPackage(ACCOUNTING)
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(
                "com.finaxis.platform.accounting.adapter..",
                "com.finaxis.platform.accounting.config..",
                "com.finaxis.platform.accounting.application.port..",
            ).because(
                "product modules consume accounting::posting and accounting::domain only; " +
                    "accounting adapters, wiring and outbound ports are module-internal",
            ).check(productionClasses)
    }

    @Test
    fun `accounting does not depend on identity lifecycle or notifications`() {
        noClasses()
            .that()
            .resideInAPackage(ACCOUNTING)
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(
                "com.finaxis.platform.iam..",
                "com.finaxis.platform.lifecycle..",
                "com.finaxis.platform.notifications..",
            ).because(
                "accounting declares its own ports and IAM and lifecycle supply the adapters, so " +
                    "the dependency points at accounting and no cycle is possible",
            ).check(productionClasses)
    }

    @Test
    fun `accounting does not depend on broker or background job infrastructure`() {
        noClasses()
            .that()
            .resideInAPackage(ACCOUNTING)
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(
                "org.springframework.amqp..",
                "io.namastack.outbox..",
                "org.jobrunr..",
            ).because(
                "ledger consistency is achieved in one PostgreSQL transaction; no broker or " +
                    "background job may sit in the posting critical path",
            ).check(productionClasses)
    }

    @Test
    fun `accounting domain stays free of framework and persistence types`() {
        noClasses()
            .that()
            .resideInAPackage("com.finaxis.platform.accounting.domain..")
            .and()
            .haveSimpleNameNotEndingWith("package-info")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(
                "com.finaxis.platform.accounting.adapter..",
                "com.finaxis.platform.accounting.config..",
                "com.finaxis.platform.jooq..",
                "org.springframework..",
                "org.jooq..",
            ).check(productionClasses)
    }

    @Test
    fun `no bean accounting exposes declares a generic method`() {
        // Spring Modulith advises every type a module EXPOSES with ModuleEntryInterceptor, which
        // renders the invoked method's signature to name its observation. DefaultObservedModule
        // .render calls FormattableType.of(resolvableType.resolve()), and ResolvableType.resolve()
        // answers null for an unresolvable type variable — so the first call to a generic method on
        // an exposed bean dies with `NullPointerException: Cannot invoke "java.lang.Class
        // .getTypeName()" because "type" is null`, inside the interceptor, before any application
        // code runs.
        //
        // That is a defect in Spring Modulith 2.1.0 rather than in the method, and it is still
        // ours to avoid: spring-boot-starter-opentelemetry is a runtime dependency, so the
        // interceptor is live in production and not merely under test. It is also invisible to
        // every unit test, because it only exists once the bean is proxied in a running context.
        //
        // PostingTransactionBoundary.execute was first written as `fun <T : Any> execute(...)` in
        // the exposed posting package and failed exactly this way. The generic seam moved to
        // application.ledger, which the module does not expose and Modulith therefore does not
        // advise, and PostingTransactions took its place with no type parameters anywhere. This
        // rule is the only thing standing between that and a silent reintroduction.
        val exposedBeans =
            productionClasses
                .filter { it.packageName in EXPOSED_PACKAGES }
                .filter { it.isMetaAnnotatedWith(SPRING_COMPONENT) }

        val offenders =
            exposedBeans
                .flatMap { type ->
                    type.methods
                        .filter { it.modifiers.contains(JavaModifier.PUBLIC) }
                        .filter { it.typeParameters.isNotEmpty() }
                        .map { "${type.simpleName}.${it.name} declares ${it.typeParameters}" }
                }.sorted()

        assertEquals(
            emptyList(),
            offenders,
            "a generic method on a bean accounting exposes throws NullPointerException inside " +
                "Spring Modulith's ModuleEntryInterceptor on its first call; keep the generic " +
                "signature in a package the module does not expose: $offenders",
        )

        // Non-vacuity, per `the accounting table rule guards tables that are actually generated`
        // above: this rule matches on a package and an annotation, so a rename or a move empties
        // the subject set and turns it green while proving nothing.
        assertEquals(
            true,
            exposedBeans.any { it.simpleName == "PostingTransactions" },
            "the rule must actually be scanning accounting's exposed beans; " +
                "PostingTransactions was not among ${exposedBeans.map { it.simpleName }}",
        )
    }

    @Test
    fun `the posting boundary is the only retry in accounting`() {
        // A second retry boundary would not be a duplicate, it would be a multiplier. Any new one
        // necessarily sits somewhere in the call tree of this one, so a serialization failure gets
        // re-run by the inner boundary before the outer one ever sees it and the budget becomes
        // MAX_ATTEMPTS squared. Nothing else in the build notices.
        val retrying =
            productionClasses
                .filter { it.packageName.startsWith(ACCOUNTING_PACKAGE) }
                .filter { type ->
                    type.directDependenciesFromSelf.any { it.targetClass.name in RETRY_TYPES }
                }.map { it.simpleName }

        assertEquals(listOf("PostingTransactionBoundary"), retrying)
        assertEquals(
            emptyList(),
            accountingMethodsAnnotatedWith(RETRYABLE).map { it.fullName },
            "Spring's @Retryable is a second way to retry",
        )
    }

    @Test
    fun `no code uses the Spring Retry library`() {
        // Spring Framework has retry of its own (ADR 0025, amendment #763).
        noClasses()
            .should()
            .dependOnClassesThat()
            .resideInAPackage("org.springframework.retry..")
            .check(productionClasses)
    }

    @Test
    fun `SERIALIZABLE is declared on exactly one accounting method`() {
        // ADR 0025: the posting path runs at SERIALIZABLE, "declared in exactly one place", and a
        // rule keeps that true. The ADR and `SerializablePostingTransaction` both said a rule did;
        // none existed (PST-17), so a second `@Transactional(isolation = SERIALIZABLE)` on a
        // repository, a service or a whole class would have passed the build. It matters because a
        // declared isolation on a method that joins an open transaction is dropped without a word
        // (`validateExistingTransaction` is false), so a second declaration reads as protection and
        // is none; the engine's own snapshot guard is what holds the level at runtime.
        //
        // Scoped to SERIALIZABLE: the read-only reporting methods declare REPEATABLE_READ for a
        // stable snapshot, which `AccountingReportingSnapshotIsolationRuleTests` pins.
        val onMethods =
            accountingMethodsAnnotatedWith(TRANSACTIONAL)
                .filter { method -> method.annotations.any { it.isSerializable() } }
                .map { "${it.owner.simpleName}.${it.name}" }
        val onClasses =
            productionClasses
                .filter { it.packageName.startsWith(ACCOUNTING_PACKAGE) }
                .filter { type -> type.annotations.any { it.isSerializable() } }
                .map { "${it.simpleName} (class level)" }

        // Equality against a NON-EMPTY expected list, so the rule cannot go green by finding
        // nothing: the one legitimate declaration has to be seen.
        assertEquals(
            listOf("SerializablePostingTransaction.run"),
            (onMethods + onClasses).sorted(),
            "SERIALIZABLE is declared once, on the bean every write path enters through",
        )
    }

    @Test
    fun `the retrying class opens no transaction itself`() {
        // A serialization failure can be raised by COMMIT, and is then thrown BY the transaction
        // interceptor, so only a retry strictly outside the transaction ever sees it. The
        // transaction is opened on a separate bean, SerializablePostingTransaction.
        val transactional =
            accountingMethodsAnnotatedWith(TRANSACTIONAL).map { it.owner.simpleName }

        assertTrue("SerializablePostingTransaction" in transactional, "the scan sees one at all")
        assertFalse("PostingTransactionBoundary" in transactional)
        assertFalse(
            productionClasses.get(PostingTransactionBoundary::class.java).carries(TRANSACTIONAL),
        )
    }

    /** An `@Transactional` whose explicitly declared `isolation` is `SERIALIZABLE`. */
    private fun JavaAnnotation<*>.isSerializable(): Boolean =
        rawType.simpleName == TRANSACTIONAL &&
            (tryGetExplicitlyDeclaredProperty("isolation").orElse(null) as? JavaEnumConstant)
                ?.name() == "SERIALIZABLE"

    /** Declared methods under `accounting` carrying an annotation with this simple name. */
    private fun accountingMethodsAnnotatedWith(annotation: String): List<JavaMethod> =
        productionClasses
            .filter { it.packageName.startsWith(ACCOUNTING_PACKAGE) }
            .flatMap { it.methods }
            .filter { it.carries(annotation) }

    private fun JavaMethod.carries(annotation: String): Boolean =
        annotations.any { it.rawType.simpleName == annotation }

    private fun JavaClass.carries(annotation: String): Boolean =
        annotations.any { it.rawType.simpleName == annotation }

    /**
     * Every Kotlin file under accounting's source root, and a refusal to scan nothing.
     *
     * The source scan in this class reads files relative to the working directory, so run from
     * anywhere else it would find no file, no offender, and pass. The scan fails instead when the
     * directory is missing or holds suspiciously few files.
     */
    private fun accountingSourceFiles(): Sequence<File> {
        val root = File(ACCOUNTING_SOURCE_ROOT)
        assertTrue(root.isDirectory, "accounting's source root is not at $root from ${File(".")}")
        val files = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(
            files.size >= MIN_ACCOUNTING_SOURCE_FILES,
            "expected at least $MIN_ACCOUNTING_SOURCE_FILES files under $root, found " +
                "${files.size}; a scan of nothing proves nothing",
        )
        return files.asSequence()
    }

    private companion object {
        const val ACCOUNTING = "com.finaxis.platform.accounting.."
        const val ACCOUNTING_PACKAGE = "com.finaxis.platform.accounting"
        const val ACCOUNTING_SOURCE_ROOT = "src/main/kotlin/com/finaxis/platform/accounting"
        const val MIN_ACCOUNTING_SOURCE_FILES = 100

        /** Annotation simple names, deliberately unqualified - see the rules that use them. */
        const val RETRYABLE = "Retryable"
        const val TRANSACTIONAL = "Transactional"

        /** Spring Framework's programmatic retry. */
        val RETRY_TYPES =
            setOf(
                "org.springframework.core.retry.RetryTemplate",
                "org.springframework.core.retry.RetryOperations",
            )

        /** The packages accounting declares as `@NamedInterface`, and therefore exposes. */
        val EXPOSED_PACKAGES =
            setOf(
                "com.finaxis.platform.accounting.application.posting",
                "com.finaxis.platform.accounting.application.subledger",
                "com.finaxis.platform.accounting.domain",
            )

        /** Spring's stereotype meta-annotation; only beans are advised by Modulith. */
        val SPRING_COMPONENT: Class<out Annotation> =
            org.springframework.stereotype.Component::class.java

        /** `Double`/`Float` as a declared type, a constructor call, or a conversion. */
        val FLOATING_POINT =
            Regex("""\b(:\s*(Double|Float)\b|(Double|Float)\s*\(|\.to(Double|Float)\s*\()""")
    }
}

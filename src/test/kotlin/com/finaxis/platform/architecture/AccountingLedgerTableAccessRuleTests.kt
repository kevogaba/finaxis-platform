package com.finaxis.platform.architecture

import com.finaxis.platform.architecture.fixtures.ledgertables.NonAccountingTableReader
import com.finaxis.platform.architecture.fixtures.ledgertables.RecordHandlingLedgerWriter
import com.finaxis.platform.architecture.fixtures.ledgertables.RecordOnlyLedgerWriter
import com.finaxis.platform.architecture.fixtures.ledgertables.TableOnlyLedgerReader
import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.domain.JavaMethodCall
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Only accounting's persistence adapters touch the ledger's generated jOOQ types (ADR 0020).
 *
 * The rule matched a table class and nothing else (SEC-13). jOOQ emits a `Record` class per table,
 * and a caller can write a ledger row with `dsl.newRecord(JOURNAL_LINE).apply { ... }.store()` and
 * name no column of the table at all, so the rule stayed green against the exact write it exists to
 * forbid; and because Kotlin reaches a table through the `references` accessors, even a plain read
 * left the table class only in a method descriptor, which ArchUnit does not treat as a dependency.
 * Both are rules over the three places the type shows up: a dependency on the table or its record,
 * and a call whose return type is one of them. Each is proved to bite on a deliberately
 * non-compliant fixture, and the set of guarded names is held to the migrations that create them,
 * so a table added by a future accounting migration is not silently unguarded.
 *
 * **What it cannot see.** It reads bytecode dependencies, so a statement written as raw SQL or
 * through `DSL.table("journal_line")` names no generated type; the generated `Keys` and `Indexes`
 * constants are not guarded (they are not a table or a record); and the migration guard finds only
 * files named `V<n>__accounting_*.sql`, so an accounting table created by a migration without that
 * infix is not noticed. `V42` still refuses the application role an `UPDATE` or `DELETE` on the
 * journal tables however it is written; a hand-written `INSERT` is caught only in review.
 */
class AccountingLedgerTableAccessRuleTests {
    private val production: JavaClasses = ProductionClasses.all

    @Test
    fun `only accounting persistence adapters touch generated accounting tables`() {
        // The generated package is excluded from the *subject* of the rule, not from its target.
        // jOOQ emits each table's nested `...Path`, its `Record`, `Keys`, `Public` and every other
        // table that holds an implicit join path to it, so the generator inevitably references its
        // own output. Those are one code generator's internal wiring, not a module consuming the
        // ledger. What the rule is about is application code, and that is what remains in scope.
        ledgerTableAccessRules().forEach { it.check(production) }
    }

    @Test
    fun `the rule refuses a ledger row written through a record with no column access`() {
        assertRefused(RecordOnlyLedgerWriter::class.java)
    }

    @Test
    fun `the rule refuses a ledger record handed in from elsewhere, with no table named`() {
        assertRefused(RecordHandlingLedgerWriter::class.java)
    }

    @Test
    fun `the rule refuses a ledger table read with no column access`() {
        assertRefused(TableOnlyLedgerReader::class.java)
    }

    @Test
    fun `the rule leaves a generated table that is not accounting's alone`() {
        val refused = refusedFixtures()
        assertFalse(
            NonAccountingTableReader::class.java.simpleName in refused,
            "a generated table that is not accounting's must be left alone:\n$refused",
        )
    }

    @Test
    fun `the table-only rule as it stood did not see the record-only writer`() {
        // The blind spot, stated: the rule as it stood sees the table class only, and the
        // record-only writer does not depend on it. If this starts failing the generated code
        // reaches the table differently, and the record half of the rule can be re-examined.
        val legacy =
            noClasses()
                .that()
                .haveSimpleName(RecordOnlyLedgerWriter::class.java.simpleName)
                .should()
                .dependOnClassesThat(
                    object : DescribedPredicate<JavaClass>("the table class alone") {
                        override fun test(input: JavaClass) =
                            input.packageName == TABLES_PACKAGE &&
                                input.simpleName in ACCOUNTING_TABLE_TYPES
                    },
                )
        assertFalse(legacy.evaluate(fixtures).hasViolation())
    }

    @Test
    fun `the accounting table rule guards tables that are actually generated`() {
        // Before `V6` the rule had nothing to find, so it reported success while proving nothing -
        // the failure mode this suite exists to catch. This is what stops it going quiet again:
        // rename or drop one of the tables and the rule silently returns to vacuous, but this
        // fails. Mutation-checked by adding a name no migration creates, which fails here.
        val generated =
            production
                .filter { it.packageName == TABLES_PACKAGE }
                .map { it.simpleName }
                .toSet()

        assertEquals(
            emptySet(),
            ACCOUNTING_TABLE_TYPES - generated,
            "the boundary rule can only guard a table that code generation actually emits",
        )
    }

    @Test
    fun `every table an accounting migration creates is a guarded name`() {
        // The other direction. The set above is a hand-maintained list, so a table created by a
        // later accounting migration (the role and partitioning work under #54 will add some) was
        // unguarded until someone remembered to name it. Derived from the migration files: any
        // `CREATE TABLE` in a `V<n>__accounting_*.sql` migration.
        val migrations =
            File(MIGRATIONS)
                .also { assertTrue(it.isDirectory, "the migration directory moved: $MIGRATIONS") }
                .listFiles { file -> ACCOUNTING_MIGRATION.matches(file.name) }
                .orEmpty()
                .sortedBy { it.name }
        assertTrue(
            migrations.size >= MIN_ACCOUNTING_MIGRATIONS,
            "expected at least $MIN_ACCOUNTING_MIGRATIONS accounting migrations, found " +
                "${migrations.map { it.name }}; the scan is looking in the wrong place",
        )

        val created =
            migrations
                .flatMap { file -> createdTables(file.readText()).map { it to file.name } }
                .toMap()
        assertTrue(
            created.size >= ACCOUNTING_TABLE_TYPES.size,
            "the scan found only ${created.keys}; it must at least see every guarded table",
        )

        val unguarded = created.filterKeys { pascalCase(it) !in ACCOUNTING_TABLE_TYPES }
        assertEquals(
            emptyMap(),
            unguarded,
            "an accounting migration created a table that AccountingLedgerTableAccessRuleTests " +
                "does not guard; add its generated type name to ACCOUNTING_TABLE_TYPES: $unguarded",
        )
    }

    private val fixtures: JavaClasses by lazy {
        ClassFileImporter().importPackages(
            FIXTURE_PACKAGE,
        )
    }

    /** Every violation the two rules report over the deliberately non-compliant fixtures. */
    private fun refusedFixtures(): String =
        ledgerTableAccessRules()
            .flatMap { rule -> rule.evaluate(fixtures).failureReport.details }
            .joinToString("\n")

    private fun assertRefused(fixture: Class<*>) {
        val refused = refusedFixtures()
        assertTrue(
            fixture.simpleName in refused,
            "${fixture.simpleName} reaches the ledger and must be refused, but the rules " +
                "reported:\n$refused",
        )
    }

    /** The two rules, over the subject every one of them shares. */
    private fun ledgerTableAccessRules(): List<ArchRule> =
        listOf(
            noClasses()
                .that(outsideTheLedgerAdapterAndTheGenerator)
                .should()
                .dependOnClassesThat(accountingJooqTypes)
                .because(BECAUSE),
            noClasses()
                .that(outsideTheLedgerAdapterAndTheGenerator)
                .should()
                .callMethodWhere(returnsAnAccountingJooqType)
                .because(BECAUSE),
        )

    private val outsideTheLedgerAdapterAndTheGenerator: DescribedPredicate<JavaClass> =
        object : DescribedPredicate<JavaClass>(
            "classes outside accounting's persistence adapters and the generated package",
        ) {
            override fun test(input: JavaClass) =
                !input.packageName.startsWith(PERSISTENCE_PACKAGE) &&
                    !input.packageName.startsWith(GENERATED_PACKAGE)
        }

    /** A generated accounting table class, or the record class of one. */
    private val accountingJooqTypes: DescribedPredicate<JavaClass> =
        object : DescribedPredicate<JavaClass>("generated accounting tables and records") {
            override fun test(input: JavaClass) = isAccountingJooqType(input)
        }

    private val returnsAnAccountingJooqType: DescribedPredicate<JavaMethodCall> =
        object : DescribedPredicate<JavaMethodCall>(
            "a method returning a generated accounting table or record",
        ) {
            override fun test(input: JavaMethodCall) =
                isAccountingJooqType(input.target.rawReturnType)
        }

    private fun isAccountingJooqType(type: JavaClass): Boolean =
        when (type.packageName) {
            TABLES_PACKAGE -> type.simpleName in ACCOUNTING_TABLE_TYPES
            RECORDS_PACKAGE -> type.simpleName.removeSuffix("Record") in ACCOUNTING_TABLE_TYPES
            else -> false
        }

    private fun createdTables(sql: String): List<String> {
        val code = sql.lines().filterNot { it.trimStart().startsWith("--") }.joinToString("\n")
        return CREATE_TABLE.findAll(code).map { it.groupValues[1].lowercase() }.toList()
    }

    private fun pascalCase(table: String) =
        table.split('_').joinToString("") { part -> part.replaceFirstChar(Char::uppercase) }

    private companion object {
        const val GENERATED_PACKAGE = "com.finaxis.platform.jooq"
        const val TABLES_PACKAGE = "com.finaxis.platform.jooq.tables"
        const val RECORDS_PACKAGE = "com.finaxis.platform.jooq.tables.records"
        const val PERSISTENCE_PACKAGE =
            "com.finaxis.platform.accounting.adapter.outbound.persistence"
        const val FIXTURE_PACKAGE = "com.finaxis.platform.architecture.fixtures.ledgertables"
        const val MIGRATIONS = "src/main/resources/db/migration"
        const val MIN_ACCOUNTING_MIGRATIONS = 8

        const val BECAUSE =
            "product modules must never read or write the general ledger directly, through a " +
                "table or through a record; they post through PostingService"

        val ACCOUNTING_MIGRATION = Regex("""V\d+__accounting_.*\.sql""")

        // An optional `public.` qualifier: new SQL qualifies every application table (#405), and
        // without it the scan reads the schema name as the table.
        val CREATE_TABLE =
            Regex("""(?i)create\s+table\s+(?:if\s+not\s+exists\s+)?(?:public\.)?([a-z_0-9]+)""")

        /**
         * Generated jOOQ table types reserved for the accounting schema. jOOQ emits every table
         * into one package, so ownership is asserted by type name, and a table created by an
         * accounting migration that is missing here fails
         * `every table an accounting migration creates is a guarded name`. Keep in sync with the
         * canonical ERD in `docs/database/accounting-erd.md`.
         *
         * The first sixteen exist as of `V10` and `GlAccountDailyBalance` as of `V14`.
         */
        val ACCOUNTING_TABLE_TYPES =
            setOf(
                "AccountingFiscalYear",
                "AccountingFiscalPeriod",
                "GlAccount",
                "GlAccountDailyBalance",
                "PostingRequest",
                "JournalEntry",
                "JournalLine",
                "PostingRule",
                "PostingRuleVersion",
                "PostingRuleLeg",
                "ControlAccountReconciliationRun",
                // The ERD's transition logs. Omitting them left the tables that record every
                // privileged state change unguarded, so code outside accounting could read them
                // while this rule still reported success.
                "GlAccountTransitionLog",
                "FiscalPeriodTransitionLog",
                "PostingRuleVersionTransitionLog",
                // Issue #48's manual-journal draft aggregate.
                "ManualJournal",
                "ManualJournalLine",
                "ManualJournalTransitionLog",
                // Issue #387's operator evidence: rebuild reasons and replaced draft versions.
                "GlAccountDailyBalanceRebuild",
                "ManualJournalRevision",
                // Issue #379's fiscal-period close request.
                "FiscalPeriodCloseRequest",
                // Issue #444's reference exchange rates and their approved tolerance.
                "ExchangeRate",
                "ExchangeRateTolerance",
                // Issue #449's approved balance-watch threshold.
                "BalanceWatchThreshold",
                // Issue #445's revaluation run and its lines, the evidence of a period-end run.
                "FxRevaluationRun",
                "FxRevaluationLine",
                // Issue #518's account-mapping sets, their mapping rows and their log.
                "GlAccountMappingSet",
                "GlAccountMapping",
                "GlAccountMappingSetTransitionLog",
                // Issue #524's surplus appropriation, its lines and their log (V74).
                "SurplusAppropriation",
                "SurplusAppropriationLine",
                "SurplusAppropriationTransitionLog",
                // Issue #520's opening-balance batch, its lines and their log (V71).
                "OpeningBalanceBatch",
                "OpeningBalanceLine",
                "OpeningBalanceBatchTransitionLog",
                // Issue #521's reporting lines and account classifications (V72).
                "ReportingLine",
                "GlAccountClassification",
                // Issue #523's chart templates and their adoption (V73).
                "ChartTemplate",
                "ChartTemplateAccount",
                "ChartTemplateAdoption",
                "ChartTemplateAdoptionTransitionLog",
            )
    }
}

package com.finaxis.platform.architecture

import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.domain.JavaModifier
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The type set the accounting module exposes to other modules, pinned (SEC-11).
 *
 * The boundary document used to say "two named interfaces and nothing else", with four types in
 * `accounting::domain`. What Spring Modulith actually exposes is wider: `@NamedInterface("domain")`
 * covers the whole `accounting.domain` package, `@NamedInterface("posting")` covers
 * `accounting.application.posting` including the `PostingTransactions` bean, and a module that
 * lists plain `accounting` (as `iam` and `lifecycle` do) may use every public type in the module's
 * root package. Nothing asserted any of it, so a type added to one of those three packages became
 * public API to every other module with no one deciding that it should.
 *
 * Each set below is therefore a decision. Adding a public top-level type to one of the packages
 * fails the matching test until the set here and the table in
 * `docs/architecture/accounting-module-boundary.md` both name it; removing one fails it the same
 * way. Narrowing a package (moving a type to one the module does not expose) is the way to take
 * something back out.
 */
class AccountingExposedSurfaceTests {
    private val production: JavaClasses = ProductionClasses.all

    @Test
    fun `the module root exposes exactly its ports and their snapshots`() {
        assertEquals(ROOT, publicTypesIn("com.finaxis.platform.accounting"))
    }

    @Test
    fun `the posting named interface exposes exactly the posting API`() {
        assertEquals(POSTING, publicTypesIn("com.finaxis.platform.accounting.application.posting"))
    }

    @Test
    fun `the domain named interface exposes exactly the domain model`() {
        assertEquals(DOMAIN, publicTypesIn("com.finaxis.platform.accounting.domain"))
    }

    @Test
    fun `the statements named interface exposes exactly the statement API`() {
        assertEquals(
            STATEMENTS,
            publicTypesIn("com.finaxis.platform.accounting.application.subledger"),
        )
    }

    /** Top-level public types of one package, by simple name; `package-info` is not a type. */
    private fun publicTypesIn(packageName: String): Set<String> =
        production
            .filter { it.packageName == packageName }
            .filter { !it.isNestedClass && JavaModifier.PUBLIC in it.modifiers }
            .map(JavaClass::getSimpleName)
            .filter { it != "package-info" }
            .toSet()

    private companion object {
        /** The root package: ports other modules implement or call, and what they exchange. */
        val ROOT =
            setOf(
                "AccountingBranchVisibility",
                "AccountingBusinessDate",
                "AccountingBusinessDateLookup",
                "AccountingCloseControls",
                "AccountingCloseReadiness",
                "AccountingDayRollover",
                "AccountingLedgerActivity",
                "AccountingPermissionGuard",
                "AccountingProofSweep",
                "AccountingTenantLookup",
                "AppropriatedFund",
                "AppropriatedFunds",
                "AppropriationDependants",
                "AppropriationPurpose",
                "CloseReadinessSnapshot",
                "ControlSubledgerKind",
                "FiscalYearState",
                "FiscalYears",
                "JournalReversalOwner",
                "LedgerAccountActivity",
                "LedgerAccountBalances",
                "LedgerAccountMovement",
                "ModuleLedgerProof",
                "OpeningBatchDrafts",
                "OpeningDetailPosting",
                "OpeningDetailTotal",
                "OpeningSubledgerDetail",
                "PeriodCloseCheck",
                "PeriodCloseReadinessSnapshot",
                "PostingPeriodAvailability",
                "ProofSweepRun",
                "RetainedEarningsReadiness",
                "SubledgerAggregate",
                "SubledgerMovement",
                "SubledgerMovementPage",
                "SubledgerPosition",
                "SubledgerProofProvider",
                "SubledgerProofQuery",
                "SubledgerStatementCursor",
                "SubledgerStatementProvider",
                "SubledgerStatementQuery",
            )

        /** `accounting::posting`: the API a product module posts through. */
        val POSTING =
            setOf(
                "AccountMappingSets",
                "ExchangeRateReference",
                "FinancialFact",
                "PostFinancialFactsCommand",
                "PostingErrorCodes",
                "PostingIntent",
                "PostingReceipt",
                // Issue #519's inter-branch receipt (ADR 0061), public in the posting package.
                "ReceiptJournal",
                "PostingService",
                "PostingTransactions",
                "PostingUnitOfWork",
                "ProductPosting",
                "ReferenceExchangeRate",
                "ReversePostingCommand",
            )

        /** `accounting::statements`: what a module that states its own positions calls (#439). */
        val STATEMENTS =
            setOf(
                "StatementWindowPolicy",
                "SubledgerStatement",
                "SubledgerStatementAssembler",
                "SubledgerStatementCursors",
                "SubledgerStatementReader",
                "SubledgerStatementRequest",
                "SubledgerStatementResume",
                "SubledgerStatementScope",
            )

        /**
         * `accounting::domain`: the whole package, deliberately. Value objects the posting API
         * speaks in, the permission catalogue and audit vocabulary, the status machines' graphs
         * and the pure policies, none of which holds a framework or persistence type.
         */
        val DOMAIN =
            setOf(
                "AccountClass",
                "AccountClassification",
                "AccountCode",
                "AccountMapping",
                "AccountMappingPolicy",
                "AccountMappingSet",
                "AccountMappingSetAggregate",
                "AccountMappingSetLifecycle",
                "AccountMappingSetStatus",
                "AccountMappingSetTransition",
                "AccountResolution",
                "AccountRole",
                "AccountUsage",
                "AccountingAuditActions",
                "AccountingContext",
                "AccountingDates",
                "AccountingPermissions",
                "AccountingSourceReference",
                "BalanceWatchKind",
                "BalanceWatchThresholdStatus",
                "CashFlowSection",
                "ChartHierarchyPolicy",
                "ChartTemplate",
                "ChartTemplateAccount",
                "ChartTemplateAdoption",
                "ChartTemplateAdoptionAggregate",
                "ChartTemplateAdoptionLifecycle",
                "ChartTemplateAdoptionStatus",
                "ChartTemplateAdoptionTransition",
                "ChartTemplateStatus",
                "ClassificationChanges",
                "ClassificationScheme",
                "ExchangeRateStatus",
                "ExchangeRateToleranceStatus",
                "ExchangeRateType",
                "ExchangeRulePolicy",
                "ExplicitPeriod",
                "FactAmount",
                "FiscalCalendarPlanner",
                "FiscalCalendarPlannerKt",
                "FiscalPeriodAggregate",
                "FiscalPeriodKey",
                "FiscalPeriodLifecycle",
                "FiscalPeriodSnapshot",
                "FiscalPeriodStatus",
                "FiscalPeriodTransition",
                "FiscalYearLayout",
                "FiscalYearPlan",
                "FiscalYearStatus",
                "FiscalYearTiling",
                "GlAccount",
                "GlAccountAggregate",
                "GlAccountDesignation",
                "GlAccountField",
                "GlAccountLifecycle",
                "GlAccountModelKt",
                "GlAccountStatus",
                "GlAccountTransition",
                "JournalEntryType",
                "LegAccount",
                "ManualJournal",
                "ManualJournalAggregate",
                "ManualJournalLifecycle",
                "ManualJournalLine",
                "ManualJournalStatus",
                "ManualJournalTransition",
                "MonetaryAmount",
                "MoneyPolicy",
                "NextPeriodSlot",
                "NormalBalance",
                "AppropriationAggregate",
                "AppropriationLifecycle",
                "AppropriationLine",
                "AppropriationLineKind",
                "AppropriationStatus",
                "AppropriationTransition",
                "SurplusAppropriation",
                "SurplusSource",
                "OpeningBatch",
                "OpeningBatchAggregate",
                "OpeningBatchLifecycle",
                "OpeningBatchStatus",
                "OpeningBatchTransition",
                "OpeningLine",
                "PeriodRules",
                "PlannedPeriod",
                "PostingDateClassification",
                "PostingDatePolicy",
                "PostingDateRequest",
                "PostingLeg",
                "PostingRequestStatus",
                "PostingRule",
                "PostingRuleLeg",
                "PostingRuleModelKt",
                "PostingRulePolicy",
                "PostingRuleSelector",
                "PostingRuleVersion",
                "PostingRuleVersionAggregate",
                "PostingRuleVersionLifecycle",
                "PostingRuleVersionStatus",
                "PostingRuleVersionTransition",
                "PostingSide",
                "ReportingLine",
                "RuleSelection",
                "WeekPatternKind",
            )
    }
}

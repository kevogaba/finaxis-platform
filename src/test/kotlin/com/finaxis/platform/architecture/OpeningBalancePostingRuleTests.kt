package com.finaxis.platform.architecture

import com.finaxis.platform.accounting.adapter.inbound.web.OpeningBalanceController
import com.finaxis.platform.accounting.application.GlAccountPostingPolicy
import com.finaxis.platform.accounting.application.opening.OpeningBatchPostingService
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaAccess
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test

/**
 * An opening-balance batch is posted, approved or reversed only through
 * [OpeningBatchPostingService] (#520, ADR 0061 D4, D5; the plan's Task 5), and only the opening
 * package and [OpeningBalanceController] reach it.
 *
 * The engine admits an `OPENING` journal on the service's authority alone: it waives the
 * prior-period and session-branch checks and the reversal refusal for the entry type. A caller
 * outside the opening package would post or reverse an opening with none of the batch's checks
 * (maker, checker, validation, lock and the first-journal guard) behind it, so the build refuses
 * one.
 */
class OpeningBalancePostingRuleTests {
    @Test
    fun `only the opening package and the opening controller reach the batch posting service`() {
        noClasses()
            .that(
                object :
                    DescribedPredicate<JavaClass>(
                        "are outside the opening package and the opening controller",
                    ) {
                    override fun test(input: JavaClass): Boolean =
                        !input.packageName.contains(".application.opening") &&
                            !input.isEquivalentTo(OpeningBalanceController::class.java)
                },
            ).should()
            .accessTargetWhere(
                object : DescribedPredicate<JavaAccess<*>>("the opening batch posting service") {
                    override fun test(input: JavaAccess<*>): Boolean =
                        input.targetOwner.isEquivalentTo(OpeningBatchPostingService::class.java)
                },
            ).because(
                "an OPENING journal skips the prior-period and session-branch checks on the " +
                    "authority of the batch's own maker-checker and lock: only that service " +
                    "may post it, and only the opening controller may call it",
            ).check(ProductionClasses.all)
    }

    /**
     * Reading `OPENING` is allowed where it is posted, judged or kept: the opening package, the
     * ledger, the domain, the observability vocabulary and persistence. [GlAccountPostingPolicy] is
     * the one more: it decides which accounts admit the entry type and posts nothing, so it is
     * named here with that reason rather than widening a package.
     */
    @Test
    fun `only the posting code reads the OPENING entry type`() {
        noClasses()
            .that(
                object :
                    DescribedPredicate<JavaClass>(
                        "are outside the posting code and its readers",
                    ) {
                    override fun test(input: JavaClass): Boolean =
                        !input.packageName.contains(".application.opening") &&
                            !input.packageName.contains(".application.ledger") &&
                            !input.packageName.contains(".domain") &&
                            !input.packageName.contains(".observability") &&
                            !input.packageName.contains(".persistence") &&
                            !input.isEquivalentTo(GlAccountPostingPolicy::class.java)
                },
            ).should()
            .accessTargetWhere(
                object : DescribedPredicate<JavaAccess<*>>("the OPENING entry type") {
                    override fun test(input: JavaAccess<*>): Boolean =
                        input.targetOwner.isEquivalentTo(JournalEntryType::class.java) &&
                            input.name == JournalEntryType.OPENING.name
                },
            ).because(
                "an OPENING journal may be posted only by the opening service through the " +
                    "engine; a caller that reads the entry type to build one would bypass the " +
                    "batch's checks",
            ).check(ProductionClasses.all)
    }
}

package com.finaxis.platform.architecture

import com.finaxis.platform.accounting.application.balances.DailyBalanceProjectionService
import com.finaxis.platform.accounting.application.balances.ProjectionFreshnessProof
import com.finaxis.platform.accounting.application.balances.ProjectionFreshnessStore
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountReconciliationService
import com.finaxis.platform.accounting.application.reconciliation.ControlAccountScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityProofSweep
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityScheduledProof
import com.finaxis.platform.accounting.application.reconciliation.JournalIntegrityStore
import com.finaxis.platform.accounting.application.watch.BalanceWatchSweep
import com.finaxis.platform.accounting.application.watch.BalanceWatchSweepStore
import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaAccess
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The two permission-free proof entry points are the scheduled proof's alone (#362).
 *
 * `ControlAccountReconciliationService.runAsSystem` and
 * `DailyBalanceProjectionService.proveAsSystem` ask no actor's permission: their authority is that
 * the platform's own sweep chose which control accounts to prove. A caller that is not the sweep
 * would be a way to run a proof, and record evidence, with no `reconciliation.run` check at all, so
 * the build refuses one - as it refuses a second caller of `BusinessDateService.advanceAsSystem`.
 *
 * The journal half's store (#361) is permission-free for the same reason and reads any tenant's
 * journals, so only the journal sweep's two classes may use it.
 */
class ScheduledProofRuleTests {
    private val production: JavaClasses = ProductionClasses.all

    @Test
    fun `only the scheduled proof calls a permission-free proof entry point`() {
        noClasses()
            .that(
                object : DescribedPredicate<JavaClass>("are not the scheduled proof") {
                    override fun test(input: JavaClass): Boolean =
                        !input.isEquivalentTo(ControlAccountScheduledProof::class.java)
                },
            ).should()
            .accessTargetWhere(
                object : DescribedPredicate<JavaAccess<*>>("a system-run proof entry point") {
                    override fun test(input: JavaAccess<*>): Boolean =
                        entryPoints.any { (owner, name) ->
                            input.targetOwner.isEquivalentTo(owner) && input.target.name == name
                        } && input.originOwner.name != input.targetOwner.name
                },
            ).because(
                "runAsSystem and proveAsSystem ask no actor permission: only the scheduled " +
                    "proof, which reads which control accounts to prove from the chart, may " +
                    "call them",
            ).check(production)
    }

    @Test
    fun `only the journal sweep reads the permission-free journal integrity store`() {
        val allowed =
            setOf(
                JournalIntegrityScheduledProof::class.java,
                JournalIntegrityProofSweep::class.java,
            )
        noClasses()
            .that(
                object : DescribedPredicate<JavaClass>("are not the journal sweep") {
                    override fun test(input: JavaClass): Boolean =
                        allowed.none { input.isEquivalentTo(it) } &&
                            !input.isAssignableTo(JournalIntegrityStore::class.java)
                },
            ).should()
            .accessTargetWhere(
                object : DescribedPredicate<JavaAccess<*>>("the journal integrity store") {
                    override fun test(input: JavaAccess<*>): Boolean =
                        input.targetOwner.isAssignableTo(JournalIntegrityStore::class.java)
                },
            ).because(
                "the journal integrity store asks no actor permission and reads any tenant: " +
                    "only the scheduled journal proof may use it",
            ).check(production)
    }

    @Test
    fun `the journal rule sees the calls it allows`() {
        val calls =
            production
                .get(JournalIntegrityScheduledProof::class.java)
                .accessesFromSelf
                .filter { it.targetOwner.isAssignableTo(JournalIntegrityStore::class.java) }
                .map { it.target.name }
                .toSet()

        assertEquals(
            setOf(
                "headerVersusLines",
                "interBranchViolations",
                "numberingCounter",
                "numberingGaps",
                "postingRuleWindowViolations",
                "realisedFxViolations",
                "yearCloseResidue",
            ),
            calls,
        )
    }

    @Test
    fun `only the freshness proof reads the permission-free projection freshness store`() {
        noClasses()
            .that(
                object : DescribedPredicate<JavaClass>("are not the freshness proof") {
                    override fun test(input: JavaClass): Boolean =
                        !input.isEquivalentTo(ProjectionFreshnessProof::class.java) &&
                            !input.isAssignableTo(ProjectionFreshnessStore::class.java)
                },
            ).should()
            .accessTargetWhere(
                object : DescribedPredicate<JavaAccess<*>>("the projection freshness store") {
                    override fun test(input: JavaAccess<*>): Boolean =
                        input.targetOwner.isAssignableTo(ProjectionFreshnessStore::class.java)
                },
            ).because(
                "the projection freshness store asks no actor permission and reads every " +
                    "tenant: only the scheduled freshness proof may use it",
            ).check(production)
    }

    @Test
    fun `only the balance watch sweep reads the permission-free watched account store`() {
        noClasses()
            .that(
                object : DescribedPredicate<JavaClass>("are not the balance watch sweep") {
                    override fun test(input: JavaClass): Boolean =
                        !input.isEquivalentTo(BalanceWatchSweep::class.java) &&
                            !input.isAssignableTo(BalanceWatchSweepStore::class.java)
                },
            ).should()
            .accessTargetWhere(
                object : DescribedPredicate<JavaAccess<*>>("the watched account store") {
                    override fun test(input: JavaAccess<*>): Boolean =
                        input.targetOwner.isAssignableTo(BalanceWatchSweepStore::class.java)
                },
            ).because(
                "the watched account store asks no actor permission and reads every tenant: " +
                    "only the scheduled balance watch may use it",
            ).check(production)
    }

    @Test
    fun `the balance watch rule sees the calls it allows`() {
        val calls =
            production
                .get(BalanceWatchSweep::class.java)
                .accessesFromSelf
                .filter { it.targetOwner.isAssignableTo(BalanceWatchSweepStore::class.java) }
                .map { it.target.name }
                .toSet()

        assertEquals(setOf("countWatchedAccounts", "watchedAccounts"), calls)
    }

    @Test
    fun `the freshness rule sees the call it allows`() {
        val calls =
            production
                .get(ProjectionFreshnessProof::class.java)
                .accessesFromSelf
                .filter { it.targetOwner.isAssignableTo(ProjectionFreshnessStore::class.java) }
                .map { it.target.name }
                .toSet()

        assertEquals(setOf("measure"), calls)
    }

    @Test
    fun `the rule sees the calls it allows`() {
        val calls =
            production
                .get(ControlAccountScheduledProof::class.java)
                .accessesFromSelf
                .filter { access -> entryPoints.any { it.second == access.target.name } }
                .map { it.target.name }
                .toSet()

        assertEquals(
            entryPoints.map { it.second }.toSet(),
            calls,
            "the scheduled proof no longer calls both entry points",
        )
    }

    private companion object {
        val entryPoints: List<Pair<Class<*>, String>> =
            listOf(
                ControlAccountReconciliationService::class.java to "runAsSystem",
                DailyBalanceProjectionService::class.java to "proveAsSystem",
            )
    }
}

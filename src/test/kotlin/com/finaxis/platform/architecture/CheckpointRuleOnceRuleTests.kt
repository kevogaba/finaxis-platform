package com.finaxis.platform.architecture

import com.finaxis.platform.accounting.application.balances.DailyBalanceProjectionService
import com.finaxis.platform.accounting.application.balances.LedgerMovementSource
import com.finaxis.platform.accounting.application.balances.ProjectionCheckpointRule
import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaAccess
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test
import kotlin.test.assertTrue

/**
 * Where a projection checkpoint may be taken is decided in one class (BAL-03).
 *
 * The rule had two implementations, kept identical by a comment, and nothing but a reviewer
 * noticing could have caught them drifting apart: a drift omits a whole balanced journal from a
 * balance, which no balanced-columns check can see. The journal-side half of the rule is the read
 * of the earliest posting date recorded behind the watermark, so the build refuses a new caller of
 * it, as it refuses a second caller of `BusinessDateService.advanceAsSystem`.
 *
 * Two classes may call it. [ProjectionCheckpointRule] is the rule. `DailyBalanceProjectionService`
 * asks the same read for a different question, how far a projection **proof** may compare the
 * journal (the build frontier, one business day past the watermark, where there is no delta to fall
 * back on), and its KDoc says why that cannot share the rule's guard. Neither places a checkpoint.
 *
 * **What this guarantees, exactly:** no third class calls that read. It does not see a second
 * *implementation* of the rule - one written as inline SQL, as the bulk copy was, never calls the
 * port at all. That is defended by `LedgerBalanceSnapshotIntegrationTests`, which runs both reads
 * against one expected sum straight off `journal_line`; this rule is the cheap half, and the only
 * one an ArchUnit rule can be. [a third class calling the read is refused] proves the rule bites:
 * it feeds the same predicate a class that does call it.
 */
class CheckpointRuleOnceRuleTests {
    private val production: JavaClasses = ProductionClasses.all

    private val fixtures: JavaClasses by lazy {
        ClassFileImporter().importPackages(
            FIXTURE_PACKAGE,
        )
    }

    @Test
    fun `only the rule and the proof frontier read the earliest unprojected posting date`() {
        rule().check(production)
    }

    @Test
    fun `a third class calling the read is refused`() {
        val violations = rule().evaluate(fixtures)

        assertTrue(violations.hasViolation(), "the rule let a third caller of the read through")
        assertTrue(
            violations.failureReport.details.any { it.contains("ThirdCheckpointCaller") },
            "the violation must name the fixture: ${violations.failureReport.details}",
        )
    }

    @Test
    fun `the rule sees the call it allows`() {
        val calls =
            production
                .get(ProjectionCheckpointRule::class.java)
                .accessesFromSelf
                .filter { it.target.name == READ }

        assertTrue(calls.isNotEmpty(), "the checkpoint rule no longer asks for it")
    }

    private fun rule(): ArchRule =
        noClasses()
            .that(
                object : DescribedPredicate<JavaClass>("are neither of the two callers") {
                    override fun test(input: JavaClass): Boolean =
                        !input.isEquivalentTo(ProjectionCheckpointRule::class.java) &&
                            !input.isEquivalentTo(DailyBalanceProjectionService::class.java)
                },
            ).should()
            .accessTargetWhere(
                object : DescribedPredicate<JavaAccess<*>>("the earliest-unprojected read") {
                    override fun test(input: JavaAccess<*>): Boolean =
                        input.target.name == READ &&
                            input.targetOwner.isEquivalentTo(LedgerMovementSource::class.java) &&
                            input.originOwner.name != input.targetOwner.name
                },
            ).because(
                "the checkpoint rule is implemented once, in ProjectionCheckpointRule; a second " +
                    "implementation can drift from it and omit a balanced journal from a balance " +
                    "without any balanced-columns check noticing. The projection proof's own " +
                    "frontier is the only other reader of it",
            )

    private companion object {
        const val READ = "earliestPostingDateRecordedAfter"
        const val FIXTURE_PACKAGE = "com.finaxis.platform.architecture.fixtures.checkpointrule"
    }
}

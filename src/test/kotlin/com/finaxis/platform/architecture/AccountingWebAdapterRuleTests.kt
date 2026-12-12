package com.finaxis.platform.architecture

import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.posting.PostingService
import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.domain.JavaField
import com.tngtech.archunit.core.domain.JavaMethodCall
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.lang.ArchCondition
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.ConditionEvents
import com.tngtech.archunit.lang.SimpleConditionEvent
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.fields
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Two rules over the accounting REST adapters (ADR 0051 decisions 3 and 10, issue #52).
 *
 * **No web adapter calls an entry that opens its own transaction.** Every accounting route runs
 * inside the SERIALIZABLE boundary the idempotency executor joins, so a route calling
 * `ManualJournalService.approve`, `PostingService.reverse` or anything on
 * `PostingTransactionBoundary` would open a second transaction inside it and fail with a 500.
 * `PostingService.post` gets no route at all (decision 11). **No request DTO carries an identity or
 * a tolerance**: the actor and organisation come from the ambient context, and a reconciliation
 * tolerance is policy (ADR 0046), so a caller can choose neither.
 *
 * Each rule is also run over deliberately non-compliant fixtures, which proves it bites.
 */
class AccountingWebAdapterRuleTests {
    @Test
    fun `accounting web adapters call no entry that opens its own transaction`() {
        transactionRule(WEB).check(ProductionClasses.all)
    }

    @Test
    fun `the transaction rule refuses each forbidden entry and only those`() {
        val result = transactionRule("$FIXTURE_WEB..").evaluate(fixtures())

        assertTrue(result.hasViolation())
        val details = result.failureReport.details.joinToString("\n")
        listOf(
            "ApprovesThroughOwnTransaction",
            "PostsDirectly",
            "ReversesDirectly",
            "UsesTheBoundary",
        ).forEach { assertTrue(details.contains(it), "$it must be refused: $details") }
        assertTrue(!details.contains("CompliantWebAdapter"), details)
    }

    @Test
    fun `the DTO rule leaves response DTOs alone`() {
        val result = dtoRule("$FIXTURE_DTO..").evaluate(fixtures())

        assertTrue(
            result.failureReport.details.none { it.contains("RequesterResponse") },
            result.failureReport.details.toString(),
        )
    }

    @Test
    fun `accounting request DTOs carry no tolerance, actor or organisation field`() {
        dtoRule(DTO).check(ProductionClasses.all)
    }

    @Test
    fun `the DTO rule refuses each forbidden field and only those`() {
        val result = dtoRule("$FIXTURE_DTO..").evaluate(fixtures())

        assertTrue(result.hasViolation())
        val violations = result.failureReport.details
        assertEquals(5, violations.size, violations.toString())
        listOf(
            "toleranceAmount",
            "actorId",
            "organisationId",
            "requestedBy",
            "decidedBy",
        ).forEach { name ->
            assertTrue(violations.any { it.contains(name) }, "$name must be refused: $violations")
        }
    }

    private fun fixtures(): JavaClasses = ClassFileImporter().importPackages(FIXTURE_ROOT)

    private fun transactionRule(packagePattern: String): ArchRule =
        noClasses()
            .that()
            .resideInAPackage(packagePattern)
            .should()
            .callMethodWhere(forbiddenEntry())
            .orShould()
            .dependOnClassesThat()
            .areAssignableTo(PostingTransactionBoundary::class.java)
            .allowEmptyShould(true)
            .because(
                "an accounting route runs inside the SERIALIZABLE boundary, so it calls only " +
                    "entries that join it; PostingService.post has no route at all (ADR 0051)",
            )

    private fun forbiddenEntry() =
        object : DescribedPredicate<JavaMethodCall>(
            "ManualJournalService.approve, PostingService.post or PostingService.reverse",
        ) {
            override fun test(call: JavaMethodCall): Boolean =
                (
                    call.targetOwner.isEquivalentTo(ManualJournalService::class.java) &&
                        call.name == "approve"
                ) ||
                    (
                        call.targetOwner.isEquivalentTo(PostingService::class.java) &&
                            call.name in setOf("post", "reverse")
                    )
        }

    private fun dtoRule(packagePattern: String): ArchRule =
        fields()
            .that()
            .areDeclaredInClassesThat()
            .resideInAPackage(packagePattern)
            .and()
            .areDeclaredInClassesThat()
            .haveSimpleNameEndingWith("Request")
            .should(notNameAnIdentityOrTolerance())
            .allowEmptyShould(true)
            .because(
                "the actor and organisation come from the ambient context and a reconciliation " +
                    "tolerance is policy, never input (ADR 0046, ADR 0051 decision 10)",
            )

    private fun notNameAnIdentityOrTolerance() =
        object : ArchCondition<JavaField>("not name an identity or a tolerance") {
            override fun check(
                field: JavaField,
                events: ConditionEvents,
            ) {
                val name = field.name.lowercase().replace("_", "")
                val forbidden =
                    FORBIDDEN_PREFIXES.any { name.startsWith(it) } || name in FORBIDDEN_NAMES
                if (forbidden) {
                    events.add(
                        SimpleConditionEvent.violated(
                            field,
                            "${field.fullName} names an identity or a tolerance",
                        ),
                    )
                }
            }
        }

    private companion object {
        const val WEB = "com.finaxis.platform.accounting.adapter.inbound.web.."
        const val DTO = "com.finaxis.platform.accounting.adapter.inbound.web.dto.."
        const val FIXTURE_ROOT = "com.finaxis.platform.architecture.fixtures.accountingweb"
        const val FIXTURE_WEB = "$FIXTURE_ROOT.web"
        const val FIXTURE_DTO = "$FIXTURE_ROOT.dto"
        val FORBIDDEN_PREFIXES = listOf("tolerance", "actor", "organisation")
        val FORBIDDEN_NAMES = setOf("requestedby", "decidedby")
    }
}

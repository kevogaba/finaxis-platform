package com.finaxis.platform.architecture

import com.finaxis.platform.common.web.idempotency.IdempotencyTransactionMode
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.domain.JavaMethod
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.lang.ArchCondition
import com.tngtech.archunit.lang.ArchRule
import com.tngtech.archunit.lang.ConditionEvents
import com.tngtech.archunit.lang.SimpleConditionEvent
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods
import org.junit.jupiter.api.Test
import org.springframework.core.annotation.AnnotatedElementUtils
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every accounting `@IdempotentMutation` declares `transaction = SERIALIZABLE` (#388, ADR 0025).
 *
 * An accounting write's services refuse to run below the isolation they own, and the `DEFAULT`
 * transaction is the executor's own at the database default: a route left on it would fail every
 * request or, for a service that only checks a weaker level, post outside the boundary that retries
 * its serialization failures. `IdempotentMutationDeclarationCheck` refuses the same at startup for
 * the routes a context serves; this rule refuses it at build time for every declaration.
 *
 * No accounting route exists before #52, so over the production classes the rule has nothing to
 * check; the fixture test proves it bites.
 */
class AccountingIdempotentMutationRuleTests {
    @Test
    fun `every accounting idempotent mutation declares the SERIALIZABLE boundary`() {
        rule("com.finaxis.platform.accounting..").check(ProductionClasses.all)
    }

    @Test
    fun `the rule refuses a route left on the DEFAULT transaction`() {
        val fixtures: JavaClasses = ClassFileImporter().importPackages(FIXTURE_PACKAGE)
        val result = rule("$FIXTURE_PACKAGE..").evaluate(fixtures)

        assertTrue(result.hasViolation())
        val violations = result.failureReport.details
        assertEquals(1, violations.size, violations.toString())
        assertTrue(violations.single().contains("DefaultTransactionWrite"), violations.toString())
    }

    private fun rule(packagePattern: String): ArchRule =
        methods()
            .that()
            .areMetaAnnotatedWith(IdempotentMutation::class.java)
            .and()
            .areDeclaredInClassesThat()
            .resideInAPackage(packagePattern)
            .should(declareSerializable())
            .allowEmptyShould(true)
            .because(
                "an accounting write owns its isolation: its route runs inside the SERIALIZABLE " +
                    "boundary, never the executor's DEFAULT transaction (ADR 0025, #388)",
            )

    private fun declareSerializable(): ArchCondition<JavaMethod> =
        object : ArchCondition<JavaMethod>("declare transaction = SERIALIZABLE") {
            override fun check(
                method: JavaMethod,
                events: ConditionEvents,
            ) {
                val mode =
                    AnnotatedElementUtils
                        .findMergedAnnotation(method.reflect(), IdempotentMutation::class.java)
                        ?.transaction
                if (mode != IdempotencyTransactionMode.SERIALIZABLE) {
                    events.add(
                        SimpleConditionEvent.violated(
                            method,
                            "${method.fullName} declares $mode",
                        ),
                    )
                }
            }
        }

    private companion object {
        const val FIXTURE_PACKAGE = "com.finaxis.platform.architecture.fixtures.idempotency"
    }
}

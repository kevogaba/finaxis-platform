package com.finaxis.platform.architecture

import com.tngtech.archunit.core.domain.JavaCall
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * The entry points that create, submit and approve an account **without a permission check** are
 * reached from the chart-template adoption alone (#523, ADR 0061 B8).
 *
 * The adoption's own two-person decision is the authority for the accounts it creates, so
 * `createForAdoption`, `submitForAdoption` and `approveForAdoption` reconcile nothing and ask for
 * no permission. Any other caller would be a way to approve an account with no grant at all.
 */
class ChartTemplateAdoptionRuleTests {
    @Test
    fun `only the chart template adoption calls the unchecked account entry points`() {
        val callers =
            ProductionClasses.all
                .flatMap { it.methodCallsFromSelf }
                .filter { it.target.name in ENTRY_POINTS }
                .groupBy({ it.target.name }, ::callerOf)
                .mapValues { it.value.toSet() }

        assertEquals(ENTRY_POINTS.associateWith { setOf(ADOPTION) }, callers)
    }

    @Test
    fun `only the adoption's classifier applies a classification from outside its service`() {
        // `apply` is internal, so its name in bytecode carries the module's suffix.
        val apply =
            callersOf("GlAccountClassificationService") { it == "apply" || it.startsWith("apply$") }

        assertEquals(setOf("GlAccountClassificationService", "ChartTemplateClassifier"), apply)
        assertEquals(setOf(ADOPTION), callersOf("ChartTemplateClassifier") { it == "classify" })
    }

    private fun callersOf(
        owner: String,
        method: (String) -> Boolean,
    ): Set<String> =
        ProductionClasses.all
            .flatMap { it.methodCallsFromSelf }
            .filter { it.targetOwner.simpleName == owner && method(it.target.name) }
            .map(::callerOf)
            .toSet()

    private fun callerOf(call: JavaCall<*>): String = call.originOwner.simpleName

    private companion object {
        const val ADOPTION = "ChartTemplateAdoptionService"
        val ENTRY_POINTS =
            listOf("createForAdoption", "submitForAdoption", "approveForAdoption")
    }
}

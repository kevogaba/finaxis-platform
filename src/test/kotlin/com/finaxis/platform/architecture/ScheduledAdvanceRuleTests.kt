package com.finaxis.platform.architecture

import com.finaxis.platform.lifecycle.application.BusinessDateAutoAdvance
import com.finaxis.platform.lifecycle.application.BusinessDateService
import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaAccess
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * `BusinessDateService.advanceAsSystem` asks no actor permission (#277, ADR 0041): its authority
 * is the tenant's opt-in, which only the scheduled advance reads. So only that service may call
 * it, as only the bootstrap may call `inviteAsSystem`. Its dry run, `previewAdvanceAsSystem`
 * (#394), asks no permission either and is held to the same caller.
 */
class ScheduledAdvanceRuleTests {
    private val production: JavaClasses = ProductionClasses.all

    @Test
    fun `only the scheduled advance moves a business date as the system`() {
        noClasses()
            .that(
                object : DescribedPredicate<JavaClass>("are not the scheduled advance") {
                    override fun test(input: JavaClass): Boolean =
                        !input.isEquivalentTo(BusinessDateAutoAdvance::class.java) &&
                            !input.isEquivalentTo(BusinessDateService::class.java)
                },
            ).should()
            .accessTargetWhere(
                object : DescribedPredicate<JavaAccess<*>>("a system-run business-date advance") {
                    override fun test(input: JavaAccess<*>): Boolean =
                        input.targetOwner.isEquivalentTo(BusinessDateService::class.java) &&
                            input.target.name in SYSTEM_ENTRIES
                },
            ).because(
                "advanceAsSystem asks no actor permission: only the scheduled advance, which " +
                    "reads the tenant's opt-in, may use it",
            ).check(production)
    }

    @Test
    fun `the rule sees the one call it allows`() {
        val calls =
            production
                .get(BusinessDateAutoAdvance::class.java)
                .accessesFromSelf
                .map { it.target.name }
                .toSet()
        assertEquals(SYSTEM_ENTRIES, calls.intersect(SYSTEM_ENTRIES), "it calls both entries")
    }

    private companion object {
        val SYSTEM_ENTRIES = setOf("advanceAsSystem", "previewAdvanceAsSystem")
    }
}

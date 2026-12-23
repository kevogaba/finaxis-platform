package com.finaxis.platform.architecture

import com.finaxis.platform.accounting.adapter.inbound.web.SurplusAppropriationController
import com.finaxis.platform.accounting.application.appropriation.AppropriationPostingService
import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaAccess
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test

/**
 * An appropriation is approved or reversed only through [AppropriationPostingService] (#524,
 * ADR 0061 D11), and only the appropriation package and [SurplusAppropriationController] reach
 * it.
 *
 * The engine admits an `APPROPRIATION` journal on retained earnings and the statutory reserve on
 * the service's authority: its maker-checker, its statutory minimum and its limit. A caller
 * outside the package would have none of them behind it, so the build refuses one.
 */
class AppropriationPostingRuleTests {
    @Test
    fun `only the appropriation package and its controller reach the posting service`() {
        noClasses()
            .that(
                object :
                    DescribedPredicate<JavaClass>(
                        "are outside the appropriation package and its controller",
                    ) {
                    override fun test(input: JavaClass): Boolean =
                        !input.packageName.contains(".application.appropriation") &&
                            !input.isEquivalentTo(SurplusAppropriationController::class.java)
                },
            ).should()
            .accessTargetWhere(
                object : DescribedPredicate<JavaAccess<*>>("the appropriation posting service") {
                    override fun test(input: JavaAccess<*>): Boolean =
                        input.targetOwner.isEquivalentTo(AppropriationPostingService::class.java)
                },
            ).because(
                "an APPROPRIATION journal is admitted on the authority of the appropriation's " +
                    "own checks: only that service may post it, and only its controller may " +
                    "call it",
            ).check(ProductionClasses.all)
    }
}

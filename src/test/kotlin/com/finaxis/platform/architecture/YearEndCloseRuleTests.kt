package com.finaxis.platform.architecture

import com.finaxis.platform.accounting.application.FiscalPeriodLifecycleService
import com.finaxis.platform.accounting.application.yearend.YearEndCloseService
import com.tngtech.archunit.base.DescribedPredicate
import com.tngtech.archunit.core.domain.JavaAccess
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import org.junit.jupiter.api.Test

/**
 * A `CLOSING` journal is posted by the close of a fiscal year's final period and by nothing else
 * (#370, ADR 0059 decision 3).
 *
 * The engine waives the backdate break-glass, the session-branch match and branch postability for
 * the entry type, because the authority is the close's own (`fiscal_period.close` and the readiness
 * policy, under the period's lock). A second caller of [YearEndCloseService] would post a
 * `CLOSING` journal with none of that behind it, so the build refuses one.
 */
class YearEndCloseRuleTests {
    @Test
    fun `only the period close posts the year-end closing journals`() {
        noClasses()
            .that(
                object : DescribedPredicate<JavaClass>("are not the fiscal period lifecycle") {
                    override fun test(input: JavaClass): Boolean =
                        !input.isEquivalentTo(FiscalPeriodLifecycleService::class.java) &&
                            !input.isEquivalentTo(YearEndCloseService::class.java)
                },
            ).should()
            .accessTargetWhere(
                object : DescribedPredicate<JavaAccess<*>>("the year-end close service") {
                    override fun test(input: JavaAccess<*>): Boolean =
                        input.targetOwner.isEquivalentTo(YearEndCloseService::class.java)
                },
            ).because(
                "a CLOSING journal skips the prior-period and session-branch checks on the " +
                    "authority of the period close that posts it: only that close may call it",
            ).check(ProductionClasses.all)
    }
}

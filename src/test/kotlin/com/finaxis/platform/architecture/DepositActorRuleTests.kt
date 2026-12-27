package com.finaxis.platform.architecture

import com.finaxis.platform.architecture.fixtures.depositactor.adapter.inbound.ForgesDepositActorFixtureController
import com.finaxis.platform.deposits.adapter.inbound.web.DepositCaller
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.application.query.UuidActorDepositFixtureQueryService
import com.tngtech.archunit.core.importer.ClassFileImporter
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The deposit caller is as strict as the foundation and regulatory ones (ReadGateRules, #587): a
 * deposit query takes a [DepositActor] first, and only `DepositCaller` builds one. Each rule is
 * proved against a planted violation and against the real code.
 */
class DepositActorRuleTests {
    private val production = ProductionClasses.all

    @Test
    fun `only the deposit caller builds or copies a deposit actor`() {
        ReadGateRules.depositActorsAreBuiltOnlyByTheCaller().check(production)
    }

    @Test
    fun `the deposit caller really builds the actor it hands on`() {
        val builds =
            production
                .get(DepositCaller::class.java)
                .accessesFromSelf
                .any {
                    it.target.name == "<init>" &&
                        it.targetOwner.isEquivalentTo(DepositActor::class.java)
                }
        assertTrue(builds, "DepositCaller must build a DepositActor from the request")
    }

    @Test
    fun `a deposit query taking bare ids is caught`() {
        val failure =
            assertFailsWith<AssertionError>("the bare-UUID actor must be refused") {
                ReadGateRules.gatedQueryMethodsTakeTheCaller().check(
                    ClassFileImporter()
                        .importPackagesOf(UuidActorDepositFixtureQueryService::class.java),
                )
            }
        assertContains(failure.message.orEmpty(), "UuidActorDepositFixtureQueryService")
    }

    @Test
    fun `a web adapter forging a deposit actor from request input is caught`() {
        val failure =
            assertFailsWith<AssertionError>("the forged actor must be refused") {
                ReadGateRules.depositActorsAreBuiltOnlyByTheCaller().check(
                    ClassFileImporter()
                        .importPackagesOf(ForgesDepositActorFixtureController::class.java),
                )
            }
        assertContains(failure.message.orEmpty(), "ForgesDepositActorFixtureController")
    }
}

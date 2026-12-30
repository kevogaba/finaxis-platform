package com.finaxis.platform.architecture

import com.finaxis.platform.architecture.fixtures.lendingactor.adapter.inbound.ForgesLendingActorFixtureController
import com.finaxis.platform.lending.adapter.inbound.web.LendingCaller
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.application.query.UuidActorLendingFixtureQueryService
import com.tngtech.archunit.core.importer.ClassFileImporter
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The lending caller is as strict as the foundation and regulatory ones (ReadGateRules, #606): a
 * lending query takes a [LendingActor] first, and only `LendingCaller` builds one. Each rule is
 * proved against a planted violation and against the real code.
 */
class LendingActorRuleTests {
    private val production = ProductionClasses.all

    @Test
    fun `only the lending caller builds or copies a lending actor`() {
        ReadGateRules.lendingActorsAreBuiltOnlyByTheCaller().check(production)
    }

    @Test
    fun `the lending caller really builds the actor it hands on`() {
        val builds =
            production
                .get(LendingCaller::class.java)
                .accessesFromSelf
                .any {
                    it.target.name == "<init>" &&
                        it.targetOwner.isEquivalentTo(LendingActor::class.java)
                }
        assertTrue(builds, "LendingCaller must build a LendingActor from the request")
    }

    @Test
    fun `a lending query taking bare ids is caught`() {
        val failure =
            assertFailsWith<AssertionError>("the bare-UUID actor must be refused") {
                ReadGateRules.gatedQueryMethodsTakeTheCaller().check(
                    ClassFileImporter()
                        .importPackagesOf(UuidActorLendingFixtureQueryService::class.java),
                )
            }
        assertContains(failure.message.orEmpty(), "UuidActorLendingFixtureQueryService")
    }

    @Test
    fun `a web adapter forging a lending actor from request input is caught`() {
        val failure =
            assertFailsWith<AssertionError>("the forged actor must be refused") {
                ReadGateRules.lendingActorsAreBuiltOnlyByTheCaller().check(
                    ClassFileImporter()
                        .importPackagesOf(ForgesLendingActorFixtureController::class.java),
                )
            }
        assertContains(failure.message.orEmpty(), "ForgesLendingActorFixtureController")
    }
}

package com.finaxis.platform.architecture

import com.finaxis.platform.architecture.fixtures.creditriskactor.adapter.inbound.ForgesCreditRiskActorFixtureController
import com.finaxis.platform.creditrisk.adapter.inbound.web.CreditRiskCaller
import com.finaxis.platform.creditrisk.application.query.CreditRiskActor
import com.finaxis.platform.creditrisk.application.query.UuidActorCreditRiskFixtureQueryService
import com.tngtech.archunit.core.importer.ClassFileImporter
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The credit risk caller is as strict as the foundation and regulatory ones (ReadGateRules, #625):
 * a credit risk query takes a [CreditRiskActor] first, and only `CreditRiskCaller` builds one. Each
 * rule is proved against a planted violation and against the real code.
 */
class CreditRiskActorRuleTests {
    private val production = ProductionClasses.all

    @Test
    fun `only the credit risk caller builds or copies a credit risk actor`() {
        ReadGateRules.creditRiskActorsAreBuiltOnlyByTheCaller().check(production)
    }

    @Test
    fun `the credit risk caller really builds the actor it hands on`() {
        val builds =
            production
                .get(CreditRiskCaller::class.java)
                .accessesFromSelf
                .any {
                    it.target.name == "<init>" &&
                        it.targetOwner.isEquivalentTo(CreditRiskActor::class.java)
                }
        assertTrue(builds, "CreditRiskCaller must build a CreditRiskActor from the request")
    }

    @Test
    fun `a credit risk query taking bare ids is caught`() {
        val failure =
            assertFailsWith<AssertionError>("the bare-UUID actor must be refused") {
                ReadGateRules.gatedQueryMethodsTakeTheCaller().check(
                    ClassFileImporter()
                        .importPackagesOf(UuidActorCreditRiskFixtureQueryService::class.java),
                )
            }
        assertContains(failure.message.orEmpty(), "UuidActorCreditRiskFixtureQueryService")
    }

    @Test
    fun `a web adapter forging a credit risk actor from request input is caught`() {
        val failure =
            assertFailsWith<AssertionError>("the forged actor must be refused") {
                ReadGateRules.creditRiskActorsAreBuiltOnlyByTheCaller().check(
                    ClassFileImporter()
                        .importPackagesOf(ForgesCreditRiskActorFixtureController::class.java),
                )
            }
        assertContains(failure.message.orEmpty(), "ForgesCreditRiskActorFixtureController")
    }
}

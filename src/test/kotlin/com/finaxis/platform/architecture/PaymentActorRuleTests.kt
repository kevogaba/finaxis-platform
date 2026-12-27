package com.finaxis.platform.architecture

import com.finaxis.platform.architecture.fixtures.paymentactor.adapter.inbound.ForgesPaymentActorFixtureController
import com.finaxis.platform.payments.adapter.inbound.web.PaymentCaller
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.query.UuidActorPaymentFixtureQueryService
import com.tngtech.archunit.core.importer.ClassFileImporter
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The payment caller is as strict as the foundation and regulatory ones (ReadGateRules, #568): a
 * payment query takes a [PaymentActor] first, and only `PaymentCaller` builds one. Each rule is
 * proved against a planted violation and against the real code.
 */
class PaymentActorRuleTests {
    private val production = ProductionClasses.all

    @Test
    fun `only the payment caller builds or copies a payment actor`() {
        ReadGateRules.paymentActorsAreBuiltOnlyByTheCaller().check(production)
        ReadGateRules.onlyListedWorkActsOnRecord().check(production)
    }

    @Test
    fun `the payment caller really builds the actor it hands on`() {
        val builds =
            production
                .get(PaymentCaller::class.java)
                .accessesFromSelf
                .any {
                    it.target.name == "<init>" &&
                        it.targetOwner.isEquivalentTo(PaymentActor::class.java)
                }
        assertTrue(builds, "PaymentCaller must build a PaymentActor from the request")
    }

    @Test
    fun `a payment query taking bare ids is caught`() {
        val failure =
            assertFailsWith<AssertionError>("the bare-UUID actor must be refused") {
                ReadGateRules.gatedQueryMethodsTakeTheCaller().check(
                    ClassFileImporter()
                        .importPackagesOf(UuidActorPaymentFixtureQueryService::class.java),
                )
            }
        assertContains(failure.message.orEmpty(), "UuidActorPaymentFixtureQueryService")
    }

    @Test
    fun `a web adapter forging a payment actor from request input is caught`() {
        val failure =
            assertFailsWith<AssertionError>("the forged actor must be refused") {
                ReadGateRules.paymentActorsAreBuiltOnlyByTheCaller().check(
                    ClassFileImporter()
                        .importPackagesOf(ForgesPaymentActorFixtureController::class.java),
                )
            }
        assertContains(failure.message.orEmpty(), "ForgesPaymentActorFixtureController")
    }
}

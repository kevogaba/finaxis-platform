package com.finaxis.platform.architecture

import com.finaxis.platform.architecture.fixtures.shareactor.adapter.inbound.ForgesShareActorFixtureController
import com.finaxis.platform.shares.adapter.inbound.web.ShareCaller
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.application.query.UuidActorShareFixtureQueryService
import com.tngtech.archunit.core.importer.ClassFileImporter
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The share caller is as strict as the foundation and regulatory ones (ReadGateRules, #553): a
 * share query takes a [ShareActor] first, and only `ShareCaller` builds one. Each rule is
 * proved against a planted violation and against the real code.
 */
class ShareActorRuleTests {
    private val production = ProductionClasses.all

    @Test
    fun `only the share caller builds or copies a share actor`() {
        ReadGateRules.shareActorsAreBuiltOnlyByTheCaller().check(production)
    }

    @Test
    fun `the share caller really builds the actor it hands on`() {
        val builds =
            production
                .get(ShareCaller::class.java)
                .accessesFromSelf
                .any {
                    it.target.name == "<init>" &&
                        it.targetOwner.isEquivalentTo(ShareActor::class.java)
                }
        assertTrue(builds, "ShareCaller must build a ShareActor from the request")
    }

    @Test
    fun `a share query taking bare ids is caught`() {
        val failure =
            assertFailsWith<AssertionError>("the bare-UUID actor must be refused") {
                ReadGateRules.gatedQueryMethodsTakeTheCaller().check(
                    ClassFileImporter()
                        .importPackagesOf(UuidActorShareFixtureQueryService::class.java),
                )
            }
        assertContains(failure.message.orEmpty(), "UuidActorShareFixtureQueryService")
    }

    @Test
    fun `a web adapter forging a share actor from request input is caught`() {
        val failure =
            assertFailsWith<AssertionError>("the forged actor must be refused") {
                ReadGateRules.shareActorsAreBuiltOnlyByTheCaller().check(
                    ClassFileImporter()
                        .importPackagesOf(ForgesShareActorFixtureController::class.java),
                )
            }
        assertContains(failure.message.orEmpty(), "ForgesShareActorFixtureController")
    }
}

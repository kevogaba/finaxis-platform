package com.finaxis.platform.architecture

import com.finaxis.platform.architecture.fixtures.memberactor.adapter.inbound.ForgesMemberActorFixtureController
import com.finaxis.platform.member.adapter.inbound.web.MemberCaller
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.application.query.UuidActorMemberFixtureQueryService
import com.tngtech.archunit.core.importer.ClassFileImporter
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The member caller is as strict as the foundation and regulatory ones (ReadGateRules, #532): a
 * member query takes a [MemberActor] first, and only `MemberCaller` builds one. Each rule is
 * proved against a planted violation and against the real code.
 */
class MemberActorRuleTests {
    private val production = ProductionClasses.all

    @Test
    fun `only the member caller builds or copies a member actor`() {
        ReadGateRules.memberActorsAreBuiltOnlyByTheCaller().check(production)
    }

    @Test
    fun `the member caller really builds the actor it hands on`() {
        val builds =
            production
                .get(MemberCaller::class.java)
                .accessesFromSelf
                .any {
                    it.target.name == "<init>" &&
                        it.targetOwner.isEquivalentTo(MemberActor::class.java)
                }
        assertTrue(builds, "MemberCaller must build a MemberActor from the request")
    }

    @Test
    fun `a member query taking bare ids is caught`() {
        val failure =
            assertFailsWith<AssertionError>("the bare-UUID actor must be refused") {
                ReadGateRules.gatedQueryMethodsTakeTheCaller().check(
                    ClassFileImporter()
                        .importPackagesOf(UuidActorMemberFixtureQueryService::class.java),
                )
            }
        assertContains(failure.message.orEmpty(), "UuidActorMemberFixtureQueryService")
    }

    @Test
    fun `a web adapter forging a member actor from request input is caught`() {
        val failure =
            assertFailsWith<AssertionError>("the forged actor must be refused") {
                ReadGateRules.memberActorsAreBuiltOnlyByTheCaller().check(
                    ClassFileImporter()
                        .importPackagesOf(ForgesMemberActorFixtureController::class.java),
                )
            }
        assertContains(failure.message.orEmpty(), "ForgesMemberActorFixtureController")
    }
}

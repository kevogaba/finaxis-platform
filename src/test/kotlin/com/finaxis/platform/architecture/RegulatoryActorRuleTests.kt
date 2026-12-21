package com.finaxis.platform.architecture

import com.finaxis.platform.architecture.fixtures.regulatoryactor.adapter.inbound.ForgesRegulatoryActorFixtureController
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.regulatory.adapter.inbound.web.RegulatoryCaller
import com.finaxis.platform.regulatory.application.query.RegulatoryActor
import com.finaxis.platform.regulatory.application.query.UuidActorRegulatoryFixtureQueryService
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.importer.ClassFileImporter
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The regulatory read caller is as strict as the foundation one (ReadGateRules, #513 follow-up 15).
 * A foundation query takes a `FoundationCaller`, whose constructors only `CallerContextResolver`
 * may call. A regulatory query takes a `RegulatoryActor`, and only `RegulatoryCaller` may build
 * one. Before this rule a regulatory query accepted any `UUID` named `actorId`, which a web adapter
 * could fill from a path or a body. These tests plant each way of doing that and prove the rules
 * refuse it, and that the real code passes.
 */
class RegulatoryActorRuleTests {
    private val production: JavaClasses = ProductionClasses.all

    @Test
    fun `only the regulatory caller builds or copies a regulatory actor`() {
        ReadGateRules.regulatoryActorsAreBuiltOnlyByTheCaller().check(production)
    }

    @Test
    fun `the regulatory caller really builds the actor it hands to the queries`() {
        // Without this, a rename of the caller would leave the rule above vacuous.
        val builds =
            production
                .get(RegulatoryCaller::class.java)
                .accessesFromSelf
                .any {
                    it.target.name == "<init>" &&
                        it.targetOwner.isEquivalentTo(RegulatoryActor::class.java)
                }
        assertTrue(builds, "RegulatoryCaller must build a RegulatoryActor from the request")
    }

    @Test
    fun `every regulatory query method takes a regulatory actor first`() {
        ReadGateRules.gatedQueryMethodsTakeTheCaller().check(production)
    }

    @Test
    fun `the regulatory queries are all marked, so the actor rule has something to bite on`() {
        val marked =
            production
                .filter { it.packageName.startsWith(REGULATORY_QUERY_PACKAGE) }
                .flatMap { it.methods }
                .filter { it.isAnnotatedWith(GatedRead::class.java) }
        // Profile (1), packs (5: pack, packs, versions, version, diff) and bindings (2).
        assertTrue(marked.size >= EXPECTED_REGULATORY_QUERIES, "found ${marked.size} marked")
    }

    @Test
    fun `a regulatory query taking a bare actor id first is caught`() {
        val failure =
            assertFailsWith<AssertionError>("the bare-UUID actor must be refused") {
                ReadGateRules.gatedQueryMethodsTakeTheCaller().check(
                    ClassFileImporter()
                        .importPackagesOf(UuidActorRegulatoryFixtureQueryService::class.java),
                )
            }
        assertContains(failure.message.orEmpty(), "UuidActorRegulatoryFixtureQueryService")
    }

    @Test
    fun `a web adapter forging a regulatory actor from request input is caught`() {
        val failure =
            assertFailsWith<AssertionError>("the forged actor must be refused") {
                ReadGateRules.regulatoryActorsAreBuiltOnlyByTheCaller().check(
                    ClassFileImporter()
                        .importPackagesOf(ForgesRegulatoryActorFixtureController::class.java),
                )
            }
        assertContains(failure.message.orEmpty(), "ForgesRegulatoryActorFixtureController")
    }

    private companion object {
        const val REGULATORY_QUERY_PACKAGE = "com.finaxis.platform.regulatory.application.query"
        const val EXPECTED_REGULATORY_QUERIES = 8
    }
}

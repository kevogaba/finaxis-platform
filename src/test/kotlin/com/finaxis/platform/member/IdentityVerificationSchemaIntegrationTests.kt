package com.finaxis.platform.member

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.member.MemberSchemaFixture.Verification
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor

/** `V82`'s constraints on `identity_verification` (#538, ADR 0062 D8, P15). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class IdentityVerificationSchemaIntegrationTests(
    dsl: DSLContext,
) {
    private val fixture = MemberSchemaFixture(dsl)
    private val organisationId = fixture.organisation()
    private val identifierId =
        fixture.identifier(
            organisationId,
            fixture.member(organisationId, fixture.branch(organisationId)),
        )

    private fun refused(
        constraint: String,
        verification: Verification,
    ) = assertViolates(constraint) {
        fixture.verification(organisationId, identifierId, verification)
    }

    @Test
    fun `the closed sets refuse an unknown source, outcome or document`() {
        refused("chk_identity_verification_source", Verification(source = "BRELA"))
        refused("chk_identity_verification_outcome", Verification(outcome = "MAYBE"))
        refused("chk_identity_verification_document", Verification(documentSeen = "LICENCE"))
    }

    @Test
    fun `a manual check names the document seen, and a source check need not`() {
        refused("chk_identity_verification_manual_document", Verification(documentSeen = null))
        fixture.verification(
            organisationId,
            identifierId,
            Verification(source = "NIDA", documentSeen = null, reference = "nida:AB-12/3+4="),
        )
    }

    @Test
    fun `a fallback reason is a code and only of a manual check`() {
        refused(
            "chk_identity_verification_fallback",
            Verification(source = "IPRS", fallbackReason = "SOURCE_UNAVAILABLE"),
        )
        refused("chk_identity_verification_fallback", Verification(fallbackReason = "OTHER"))
        listOf("SOURCE_NOT_CONFIGURED", "SOURCE_UNAVAILABLE").forEach {
            fixture.verification(organisationId, identifierId, Verification(fallbackReason = it))
        }
    }

    @Test
    fun `an external reference is short and opaque`() {
        listOf("", "x".repeat(129), "{\"name\":\"A\"}", "two words").forEach {
            refused("chk_identity_verification_reference", Verification(reference = it))
        }
        fixture.verification(
            organisationId,
            identifierId,
            Verification(reference = "x".repeat(128)),
        )
    }

    @Test
    fun `the identifier is the same tenant's`() {
        assertViolates("fk_identity_verification_identifier") {
            fixture.verification(fixture.organisation(), identifierId)
        }
    }
}

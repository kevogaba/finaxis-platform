package com.finaxis.platform.member

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.member.MemberSchemaFixture.Identifier
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.time.OffsetDateTime

/** `V81`'s constraints on `member_identifier` (#537, ADR 0062 D4, P4). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class MemberIdentifierSchemaIntegrationTests(
    dsl: DSLContext,
) {
    private val fixture = MemberSchemaFixture(dsl)
    private val organisationId = fixture.organisation()
    private val branchId = fixture.branch(organisationId)

    private fun member() = fixture.member(organisationId, branchId)

    private fun refused(
        constraint: String,
        identifier: Identifier,
    ) = assertViolates(constraint) {
        fixture.identifier(organisationId, member(), identifier)
    }

    @Test
    fun `an identifier's shape checks refuse their rows`() {
        refused("chk_member_identifier_type", Identifier(type = "DRIVING_LICENCE"))
        refused("chk_member_identifier_blind_index", Identifier(index = ByteArray(31)))
        refused("chk_member_identifier_verification", Identifier(verification = "PENDING"))
        refused(
            "chk_member_identifier_superseded",
            Identifier(live = true, supersededAt = OffsetDateTime.now()),
        )
        refused(
            "chk_member_identifier_expiry",
            Identifier(type = "PHONE", expiresOn = LocalDate.EPOCH),
        )
        fixture.identifier(organisationId, member(), Identifier(expiresOn = LocalDate.EPOCH))
    }

    @Test
    fun `a live value is unique per tenant and type, but an email address is not`() {
        fixture.identifier(organisationId, member(), Identifier(live = true))

        refused("uq_member_identifier_live", Identifier(live = true))
        // A draft, another type and another tenant may hold the same index.
        fixture.identifier(organisationId, member(), Identifier())
        fixture.identifier(organisationId, member(), Identifier("PASSPORT", live = true))
        val other = fixture.organisation()
        val theirs = fixture.member(other, fixture.branch(other))
        fixture.identifier(other, theirs, Identifier(live = true))
        repeat(2) {
            fixture.identifier(organisationId, member(), Identifier("EMAIL", live = true))
        }
    }

    @Test
    fun `a member holds one current identifier of each type, of its own tenant`() {
        val member = member()
        fixture.identifier(
            organisationId,
            member,
            Identifier(supersededAt = OffsetDateTime.now()),
        )
        fixture.identifier(organisationId, member)

        assertViolates("uq_member_identifier_current") {
            fixture.identifier(organisationId, member)
        }
        assertViolates("fk_member_identifier_member") {
            fixture.identifier(fixture.organisation(), member)
        }
    }
}

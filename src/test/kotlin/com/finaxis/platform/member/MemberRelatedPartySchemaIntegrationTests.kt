package com.finaxis.platform.member

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.member.MemberSchemaFixture.Party
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal

/** `V83`'s constraints on `member_related_party` (#539). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class MemberRelatedPartySchemaIntegrationTests(
    dsl: DSLContext,
) {
    private val fixture = MemberSchemaFixture(dsl)
    private val organisationId = fixture.organisation()
    private val branchId = fixture.branch(organisationId)

    private fun member() = fixture.member(organisationId, branchId)

    private fun refused(
        constraint: String,
        party: Party,
    ) = assertViolates(constraint) {
        fixture.relatedParty(organisationId, member(), party)
    }

    @Test
    fun `a related party's shape checks refuse their rows`() {
        refused("chk_member_related_party_kind", Party(kind = "FRIEND"))
        refused("chk_member_related_party_name", Party(name = ""))
        refused("chk_member_related_party_relationship", Party(relationship = "x".repeat(61)))
        refused("chk_member_related_party_allocation", Party(kind = "NOMINEE"))
        refused("chk_member_related_party_allocation", Party(percent = BigDecimal.ONE))
        refused(
            "chk_member_related_party_allocation_range",
            Party(kind = "NOMINEE", percent = BigDecimal("100.01")),
        )
        refused("chk_member_related_party_guardian", Party(guardianName = "Juma"))
        refused(
            "chk_member_related_party_identification",
            Party(identificationType = "PASSPORT"),
        )
        refused(
            "chk_member_related_party_identification_type",
            Party(identificationType = "LICENCE", identificationNumber = "sealed"),
        )
        fixture.relatedParty(
            organisationId,
            member(),
            Party(kind = "NOMINEE", percent = BigDecimal("100.00")),
        )
    }

    @Test
    fun `a related party belongs to a member of its own tenant`() {
        val member = member()

        assertViolates("fk_member_related_party_member") {
            fixture.relatedParty(fixture.organisation(), member)
        }
    }
}

package com.finaxis.platform.member

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.transitions.TransitionLog
import com.finaxis.platform.common.transitions.TransitionLogRepository
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_ADDRESS
import com.finaxis.platform.jooq.tables.references.MEMBER_PERSON
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.REFERENCE_SEQUENCE
import com.finaxis.platform.member.MemberSchemaFixture.Row
import org.jooq.DSLContext
import org.jooq.Field
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.core.io.ClassPathResource
import org.springframework.test.context.TestConstructor
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/** `V76`'s constraints, backfill and log writer on PostgreSQL (#532, ADR 0062). */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class MemberSchemaIntegrationTests(
    private val dsl: DSLContext,
    private val transitionLogs: TransitionLogRepository,
) {
    private val fixture = MemberSchemaFixture(dsl)
    private val organisationId = fixture.organisation()
    private val branchId = fixture.branch(organisationId)

    @Test
    fun `a member's shape checks refuse their rows`() {
        val id = fixture.member(organisationId, branchId)

        fun refused(
            constraint: String,
            row: Row,
        ) = assertViolates(constraint) { fixture.member(organisationId, branchId, row) }
        refused("chk_member_type", Row(type = "TRUST"))
        refused("chk_member_status", Row(status = "CLOSED"))
        refused("chk_member_number_admitted", Row("000001", "DRAFT", admittedOn = null))
        refused("chk_member_number_admitted", Row(status = "ACTIVE", admittedOn = LocalDate.EPOCH))
        assertViolates("chk_member_admitted_on") { set(id, MEMBER.ADMITTED_ON, LocalDate.EPOCH) }
        assertViolates("chk_member_exited_on") { set(id, MEMBER.EXITED_ON, LocalDate.EPOCH) }
        assertViolates("chk_member_submitted_pair") { set(id, MEMBER.SUBMITTED_BY, uuidV7()) }
        assertViolates("chk_member_status_reason") { set(id, MEMBER.STATUS_REASON, "") }
        assertViolates("chk_member_display_name") { set(id, MEMBER.DISPLAY_NAME, "  ") }
    }

    @Test
    fun `an application past submission names its submitter`() {
        for (status in listOf("SUBMITTED", "UNDER_REVIEW", "APPROVED")) {
            assertViolates("chk_member_submitted_state") {
                fixture.member(organisationId, branchId, Row(status = status))
            }
            fixture.member(organisationId, branchId, Row(status = status, submittedBy = uuidV7()))
        }
    }

    @Test
    fun `numbers are unique per tenant and the home branch belongs to the tenant`() {
        fixture.member(organisationId, branchId, Row("000001"))
        assertViolates("uq_member_number") {
            fixture.member(organisationId, branchId, Row("000001"))
        }
        val other = fixture.organisation()
        fixture.member(other, fixture.branch(other), Row("000001"))
        assertViolates("fk_member_home_branch") { fixture.member(other, branchId) }
    }

    @Test
    fun `person and address rows are tenant bound and one address per type is current`() {
        val member = fixture.member(organisationId, branchId)
        val other = fixture.organisation()
        assertViolates("fk_member_person_member") { person(other, member) }
        assertViolates("chk_member_person_gender") { person(organisationId, member, "X") }
        person(organisationId, member, "FEMALE")

        assertViolates("fk_member_address_member") { address(other, member) }
        address(organisationId, member)
        assertViolates("uq_member_address_current") { address(organisationId, member) }
        dsl
            .update(MEMBER_ADDRESS)
            .set(MEMBER_ADDRESS.ENDED_AT, OffsetDateTime.now())
            .where(MEMBER_ADDRESS.MEMBER_ID.eq(member))
            .execute()
        address(organisationId, member)
    }

    @Test
    fun `a member transition is logged with its tenant and branch`() {
        val member = fixture.member(organisationId, branchId)
        val actor = uuidV7()

        transitionLogs.save(submitted(member, actor.toString()))

        val row =
            dsl
                .selectFrom(MEMBER_TRANSITION_LOG)
                .where(MEMBER_TRANSITION_LOG.ENTITY_ID.eq(member))
                .fetchSingle()
        assertEquals(organisationId, row.organisationId)
        assertEquals(branchId, row.branchId)
        assertEquals("SUBMITTED", row.statusTo)
        assertEquals(actor, row.createdBy)
        assertFalse("never stored" in row.metadataJsonb!!.data())
    }

    @Test
    fun `the log writer refuses an unknown actor, a missing tenant and other metadata`() {
        val member = fixture.member(organisationId, branchId)
        val log = submitted(member, uuidV7().toString())

        assertFailsWith<IllegalStateException> {
            transitionLogs.save(log.copy(actorId = "system"))
        }
        assertFailsWith<IllegalArgumentException> {
            transitionLogs.save(log.copy(metadata = emptyMap()))
        }
        assertFailsWith<IllegalStateException> {
            transitionLogs.save(log.copy(metadata = log.metadata + ("note" to "free text")))
        }
        assertEquals(0, dsl.fetchCount(MEMBER_TRANSITION_LOG, loggedFor(member)))
    }

    @Test
    fun `a log row cannot name another tenant's member`() {
        val other = fixture.organisation()
        val member = fixture.member(other, fixture.branch(other))

        assertViolates("fk_member_transition_log_member") {
            transitionLogs.save(submitted(member, uuidV7().toString()))
        }
    }

    @Test
    fun `the backfill gives an ordinary tenant its member counter`() {
        val tenant = fixture.organisation()
        val counter =
            REFERENCE_SEQUENCE.ORGANISATION_ID
                .eq(tenant)
                .and(REFERENCE_SEQUENCE.SEQUENCE_CODE.eq("SACCO_MEMBER"))
        assertEquals(0, dsl.fetchCount(REFERENCE_SEQUENCE, counter))
        val script =
            ClassPathResource("db/migration/V76__member_register.sql")
                .inputStream
                .use { it.readAllBytes().decodeToString() }
        val backfill =
            "INSERT INTO reference_sequence (" +
                script.substringAfter("INSERT INTO reference_sequence (").substringBefore(";")

        dsl.execute(backfill)

        assertEquals(
            1L,
            dsl
                .select(REFERENCE_SEQUENCE.NEXT_VALUE)
                .from(REFERENCE_SEQUENCE)
                .where(counter)
                .fetchSingle(REFERENCE_SEQUENCE.NEXT_VALUE),
        )
    }

    private fun loggedFor(member: UUID) = MEMBER_TRANSITION_LOG.ENTITY_ID.eq(member)

    private fun submitted(
        member: UUID,
        actorId: String,
    ) = TransitionLog(
        aggregateType = "MEMBER",
        aggregateId = member.toString(),
        transition = "SUBMIT",
        fromState = "DRAFT",
        toState = "SUBMITTED",
        actorType = "USER",
        actorId = actorId,
        reason = "never stored",
        comment = null,
        metadata =
            mapOf(
                "organisationId" to organisationId.toString(),
                "branchId" to branchId.toString(),
            ),
        occurredAt = Instant.now(),
        createdAt = Instant.now(),
        correlationId = null,
        requestId = null,
    )

    @Test
    fun `the platform and bootstrap organisations hold the member counter`() {
        val counted =
            dsl.fetchCount(
                REFERENCE_SEQUENCE,
                REFERENCE_SEQUENCE.SEQUENCE_CODE
                    .eq("SACCO_MEMBER")
                    .and(
                        REFERENCE_SEQUENCE.ORGANISATION_ID.`in`(
                            UUID.fromString("00000000-0000-0000-0000-000000000000"),
                            UUID.fromString("22222222-2222-2222-2222-222222222222"),
                        ),
                    ),
            )

        assertEquals(2, counted)
    }

    private fun <T> set(
        memberId: UUID,
        field: Field<T>,
        value: T,
    ) {
        dsl
            .update(MEMBER)
            .set(field, value)
            .where(MEMBER.ID.eq(memberId))
            .execute()
    }

    private fun person(
        tenant: UUID,
        member: UUID,
        gender: String? = null,
    ) {
        val now = OffsetDateTime.now()
        dsl
            .insertInto(MEMBER_PERSON)
            .set(MEMBER_PERSON.MEMBER_ID, member)
            .set(MEMBER_PERSON.ORGANISATION_ID, tenant)
            .set(MEMBER_PERSON.FIRST_NAME, "Test")
            .set(MEMBER_PERSON.LAST_NAME, "Member")
            .set(MEMBER_PERSON.GENDER, gender)
            .set(MEMBER_PERSON.CREATED_AT, now)
            .set(MEMBER_PERSON.UPDATED_AT, now)
            .execute()
    }

    private fun address(
        tenant: UUID,
        member: UUID,
    ) {
        val now = OffsetDateTime.now()
        dsl
            .insertInto(MEMBER_ADDRESS)
            .set(MEMBER_ADDRESS.ORGANISATION_ID, tenant)
            .set(MEMBER_ADDRESS.MEMBER_ID, member)
            .set(MEMBER_ADDRESS.ADDRESS_TYPE, "PHYSICAL")
            .set(MEMBER_ADDRESS.LINE_1, "1 Test Street")
            .set(MEMBER_ADDRESS.COUNTRY_CODE, "KE")
            .set(MEMBER_ADDRESS.CREATED_AT, now)
            .set(MEMBER_ADDRESS.UPDATED_AT, now)
            .execute()
    }
}

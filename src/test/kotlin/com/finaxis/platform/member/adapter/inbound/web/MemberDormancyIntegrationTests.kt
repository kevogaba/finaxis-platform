package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_DISPATCH
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.MemberActivity
import com.finaxis.platform.member.application.dormancy.MemberDormancyDaily
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertEquals

/** A product's activity as a test states it; it runs for no tenant until told to. */
class FakeMemberActivity : MemberActivity {
    private val starts = ConcurrentHashMap<UUID, LocalDate>()
    private val used = ConcurrentHashMap<UUID, LocalDate>()

    override fun coversFrom(organisationId: UUID): LocalDate? = starts[organisationId]

    override fun lastActivity(
        organisationId: UUID,
        memberIds: Set<UUID>,
    ): Map<UUID, LocalDate> = memberIds.mapNotNull { id -> used[id]?.let { id to it } }.toMap()

    fun runsFrom(
        organisation: UUID,
        date: LocalDate,
    ) {
        starts[organisation] = date
    }

    fun used(
        member: UUID,
        on: LocalDate,
    ) {
        used[member] = on
    }
}

/** The daily dormancy work (#547, ADR 0062): who it makes dormant, when, and as whom. */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    MemberExitCompletionApiIntegrationTests.Products::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class MemberDormancyIntegrationTests
    @Autowired
    constructor(
        private val mvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberApplicationApiTestSupport(
            mvc,
            dsl,
            apiJsonCodec,
            organisationProvisioningService,
        ) {
        @Autowired private lateinit var daily: MemberDormancyDaily

        @Autowired private lateinit var activity: FakeMemberActivity

        @Test
        fun `with no product reporting activity nobody becomes dormant`() {
            val society = society()
            val member = admitted(society)

            runOn(society, TODAY.plusYears(10))

            assertEquals("ACTIVE", status(member))
        }

        @Test
        fun `a quiet member becomes dormant once, as the system, and is told`() {
            val society = society()
            val member = admitted(society)
            activity.runsFrom(society.tenant.id, TODAY)

            runOn(society, DUE.minusDays(1))
            assertEquals("ACTIVE", status(member))
            runOn(society, DUE)
            runOn(society, DUE)

            assertEquals("DORMANT", status(member))
            val standing = read(society.officer, "$member/standing")
            assertEquals("DORMANT", standing.text("status"))
            val log =
                dsl
                    .selectFrom(MEMBER_TRANSITION_LOG)
                    .where(MEMBER_TRANSITION_LOG.ENTITY_ID.eq(member))
                    .and(MEMBER_TRANSITION_LOG.TRANSITION_NAME.eq("MARK_DORMANT"))
                    .fetch()
            assertEquals(1, log.size)
            val audit =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.tenant.id))
                    .and(AUDIT_EVENT.ACTION.eq("member.dormancy_mark"))
                    .fetch()
                    .single()
            assertEquals("SYSTEM", audit.actorType)
            assertEquals(null, audit.actorUserId)
            // One notice on each channel.
            assertEquals(
                2,
                dsl.fetchCount(
                    NOTIFICATION_DISPATCH,
                    NOTIFICATION_DISPATCH.RECIPIENT_ID
                        .eq(member)
                        .and(NOTIFICATION_DISPATCH.EVENT_CODE.eq("member.dormant")),
                ),
            )
        }

        @Test
        fun `activity, a late history start and a reactivation each restart the clock`() {
            val society = society()
            val member = admitted(society)
            activity.runsFrom(society.tenant.id, TODAY.plusMonths(2))

            // A product that started late cannot say the member was quiet before.
            runOn(society, DUE)
            assertEquals("ACTIVE", status(member))

            activity.used(member, TODAY.plusMonths(6))
            runOn(society, TODAY.plusMonths(14))
            assertEquals("ACTIVE", status(member))
            runOn(society, TODAY.plusMonths(18))
            assertEquals("DORMANT", status(member))

            dateOnly(society.tenant.id, TODAY.plusMonths(20))
            reactivate(society, member)
            runOn(society, TODAY.plusMonths(31))
            assertEquals("ACTIVE", status(member))
            runOn(society, TODAY.plusMonths(32))
            assertEquals("DORMANT", status(member))
        }

        @Test
        fun `a waiting status change, another status and a suspended tenant are left alone`() {
            val society = society()
            val waiting = admitted(society)
            val suspended = admitted(society, "19900132CD", "+255712000222")
            activity.runsFrom(society.tenant.id, TODAY)
            ask(society.holder(MemberPermissions.STATUS_CHANGE), waiting, "SUSPEND")
            state(suspended, "SUSPENDED")

            runOn(society, DUE)

            assertEquals("ACTIVE", status(waiting))
            assertEquals("SUSPENDED", status(suspended))

            val other = society()
            val member = admitted(other)
            activity.runsFrom(other.tenant.id, TODAY)
            tenantStatus(other, "SUSPENDED")
            runOn(other, DUE)
            assertEquals("ACTIVE", status(member))
            tenantStatus(other, "ACTIVE")
            runOn(other, DUE)
            assertEquals("DORMANT", status(member))
        }

        private fun runOn(
            society: Society,
            date: LocalDate,
        ) {
            dateOnly(society.tenant.id, date)
            daily.run()
        }

        private fun admitted(
            society: Society,
            nationalId: String = "19900131AB",
            phone: String = society.rules.phone,
        ): UUID {
            val member = approved(society, nationalId, phone)
            act(society.approver, member, "admit").expect(200)
            return member
        }

        private fun ask(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            kind: String,
        ): UUID =
            UUID.fromString(
                mvc
                    .post("${ApiPaths.MEMBERS}/$member/status-requests") {
                        header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                        contentType = MediaType.APPLICATION_JSON
                        content =
                            """{"kind":"$kind","reason":"Reason",""" +
                            """"row_version":${version(member)}}"""
                        with(authentication(token))
                    }.expect(201)
                    .text("id"),
            )

        private fun reactivate(
            society: Society,
            member: UUID,
        ) {
            val request =
                ask(society.holder(MemberPermissions.STATUS_CHANGE), member, "REACTIVATE")
            act(
                society.holder(MemberPermissions.STATUS_APPROVE),
                member,
                "status-requests/$request/approve",
                attempt = Attempt(0),
            ).expect(200)
        }

        private fun state(
            member: UUID,
            status: String,
        ) {
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, status)
                .where(MEMBER.ID.eq(member))
                .execute()
        }

        private fun tenantStatus(
            society: Society,
            status: String,
        ) {
            database.ownerDsl
                .update(ORGANISATION)
                .set(ORGANISATION.STATUS, status)
                .where(ORGANISATION.ID.eq(society.tenant.id))
                .execute()
        }

        private companion object {
            /** A whole 12-month period after admission on [TODAY]. */
            val DUE: LocalDate = TODAY.plusMonths(12)
        }
    }

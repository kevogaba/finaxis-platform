package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_STATUS_REQUEST
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_DISPATCH
import com.finaxis.platform.jooq.tables.references.ORGANISATION_SETTING
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.MemberDataEraser
import com.finaxis.platform.member.application.privacy.MemberExportStore
import com.finaxis.platform.member.domain.MemberEvents
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.jooq.JSONB
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Full-stack proof of suspension, its lifting and reactivation (#547, ADR 0062 D9). */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberStatusRequestApiIntegrationTests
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
        @Autowired private lateinit var erasers: List<MemberDataEraser>

        @Autowired private lateinit var exports: MemberExportStore

        @Test
        fun `a second person suspends and lifts, and the member is told of the suspension`() {
            val society = society()
            val member = admitted(society)
            val checker = society.holder(MemberPermissions.STATUS_APPROVE)
            val proposer = society.holder(MemberPermissions.STATUS_CHANGE)

            val asked = ask(proposer, member, "SUSPEND", "Arrears under review").expect(201)
            assertEquals(setOf("id", "member_id", "status", "row_version"), asked.fields())
            assertEquals("ACTIVE", status(member))
            val queued = queue(society.officer).single()
            assertEquals(member(member).memberNumber, queued.text("member_number"))
            assertEquals("SUSPEND", queued.text("kind"))
            assertNull(queued.get("reason"))
            assertEquals(listOf(proposer.userId()), queued.people())
            val waiting = read(society.officer, "$member")
            assertEquals(asked.text("id"), waiting.text("pending_status_request_id"))

            val approved = step(checker, member, asked.text("id"), "approve").expect(200)

            assertEquals("APPROVED", approved.text("status"))
            assertEquals("SUSPENDED", status(member))
            val decided = list(society.officer, member).single()
            assertEquals(listOf(proposer.userId(), checker.userId()), decided.people())
            assertNull(read(society.officer, "$member").nullable("pending_status_request_id"))
            val standing = read(society.officer, "$member/standing")
            assertEquals("SUSPENDED", standing.text("status"))
            val restrictions = standing.required("restrictions").toList().map { it.asString() }
            assertTrue("SUSPENDED" in restrictions, "$restrictions")
            // One notice on each channel.
            assertEquals(2, notices(member))
            assertEquals(0, queue(society.officer).size)
            assertEquals(1, queue(society.officer, "?status=APPROVED").size)
            assertEquals(1, audits(society.tenant.id, "member.status_request"))
            assertEquals(1, audits(society.tenant.id, "member.status_approve"))

            val lift = ask(proposer, member, "LIFT", "Arrears paid").expect(201)
            step(checker, member, lift.text("id"), "approve").expect(200)

            assertEquals("ACTIVE", status(member))
            assertEquals(2, notices(member))
            val rows = list(society.officer, member)
            assertEquals(listOf("LIFT", "SUSPEND"), rows.map { it.text("kind") })
            assertEquals("Arrears paid", rows[0].text("reason"))
        }

        @Test
        fun `a dormant member is reactivated, and only from the state a change starts in`() {
            val society = society()
            val member = admitted(society)
            val both =
                society.holder(MemberPermissions.STATUS_CHANGE, MemberPermissions.STATUS_APPROVE)
            val checker = society.holder(MemberPermissions.STATUS_APPROVE)
            listOf("LIFT", "REACTIVATE").forEach {
                assertCode("member.status_request_not_allowed", ask(both, member, it), 409)
            }
            assertCode("member.reason_required", ask(both, member, "SUSPEND", "\\u200B"), 422)
            assertCode("member.stale", ask(both, member, "SUSPEND", version = 0), 409)

            state(member, "DORMANT")
            assertCode("member.status_request_not_allowed", ask(both, member, "SUSPEND"), 409)
            val asked = ask(both, member, "REACTIVATE").expect(201).text("id")
            assertCode("member.status_request_pending", ask(both, member, "REACTIVATE"), 409)

            // The member moved on since the change was asked.
            state(member, "EXITING")
            assertCode(
                "member.status_request_not_allowed",
                step(checker, member, asked, "approve"),
                409,
            )
            state(member, "DORMANT")
            step(checker, member, asked, "approve").expect(200)
            assertEquals("ACTIVE", status(member))
            assertEquals(0, notices(member))
        }

        @Test
        fun `the requester decides nothing and only the requester withdraws`() {
            val society = society()
            val member = admitted(society)
            val both =
                society.holder(MemberPermissions.STATUS_CHANGE, MemberPermissions.STATUS_APPROVE)
            val other =
                society.holder(MemberPermissions.STATUS_CHANGE, MemberPermissions.STATUS_APPROVE)
            val request = ask(both, member, "SUSPEND").expect(201).text("id")

            listOf("approve" to null, "reject" to "No").forEach { (route, reason) ->
                assertCode(
                    "member.status_checker_is_requester",
                    step(both, member, request, route, reason),
                    403,
                )
            }
            assertCode(
                "member.status_request_not_requester",
                step(other, member, request, "withdraw"),
                403,
            )
            assertEquals(1, denials(society, "member.status_approve"))
            assertEquals(1, denials(society, "member.status_reject"))
            assertEquals(1, denials(society, "member.status_withdraw"))
            assertCode(
                "member.status_request_stale",
                act(other, member, "status-requests/$request/approve", attempt = Attempt(9)),
                409,
            )

            step(both, member, request, "withdraw").expect(200)
            assertCode(
                "member.status_request_not_pending",
                step(other, member, request, "approve"),
                409,
            )
            val second = ask(both, member, "SUSPEND").expect(201).text("id")
            step(other, member, second, "reject").expect(400)
            step(other, member, second, "reject", "Not proven").expect(200)

            val rows = list(society.officer, member)
            assertEquals(listOf("REJECTED", "WITHDRAWN"), rows.map { it.text("status") })
            assertEquals("Not proven", rows[0].text("decision_reason"))
            assertEquals("ACTIVE", status(member))
        }

        @Test
        fun `with the switch off the requester decides their own, if they may approve`() {
            val society = society()
            val member = admitted(society)
            switchOff(society.tenant.id)
            val proposer = society.holder(MemberPermissions.STATUS_CHANGE)
            val asked = ask(proposer, member, "SUSPEND").expect(201).text("id")
            step(proposer, member, asked, "approve").expect(403)
            step(proposer, member, asked, "withdraw").expect(200)

            val both =
                society.holder(MemberPermissions.STATUS_CHANGE, MemberPermissions.STATUS_APPROVE)
            val own = ask(both, member, "SUSPEND").expect(201).text("id")
            step(both, member, own, "approve").expect(200)

            assertEquals("SUSPENDED", status(member))
            val audit =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.tenant.id))
                    .and(AUDIT_EVENT.ACTION.eq("member.status_approve"))
                    .fetchSingle()
            assertEquals("HIGH", audit.severity)
            assertTrue("selfApproved" in checkNotNull(audit.metadataJsonb).data())
        }

        @Test
        fun `another branch sees and changes nothing`() {
            val society = society()
            val member = admitted(society)
            val request =
                ask(society.holder(MemberPermissions.STATUS_CHANGE), member, "SUSPEND")
                    .expect(201)
                    .text("id")
            val elsewhere = seedUser("status-elsewhere")
            val codes = arrayOf(MemberPermissions.STATUS_CHANGE, MemberPermissions.STATUS_APPROVE)
            fixture.grantBranchPermissionsWithViews(
                society.tenant.id,
                branch(society.tenant.id),
                elsewhere,
                *codes,
            )
            val remote =
                token(society.tenant.id, elsewhere, codes.toSet() + MemberPermissions.VIEW)

            get(remote, "${ApiPaths.MEMBERS}/$member/status-requests").expect(403)
            ask(remote, member, "SUSPEND").expect(403)
            step(remote, member, request, "approve").expect(403)
            step(remote, member, request, "withdraw").expect(403)
            assertEquals(0, queue(remote).size)
            get(society.officer, "${ApiPaths.MEMBER_STATUS_REQUESTS}?kind=EXIT").expect(400)
            assertEquals(1, queue(society.officer, "?kind=SUSPEND").size)
            assertEquals(0, queue(society.officer, "?kind=LIFT").size)
        }

        @Test
        fun `the reasons are exported, and an erasure overwrites them`() {
            val society = society()
            val member = admitted(society)
            val request =
                ask(society.holder(MemberPermissions.STATUS_CHANGE), member, "SUSPEND", "Fraud")
                    .expect(201)
                    .text("id")
            val checker = society.holder(MemberPermissions.STATUS_APPROVE)
            step(checker, member, request, "reject", "Unfounded").expect(200)

            val held =
                withRequestContext {
                    TenantDataScope.within(society.tenant.id) {
                        exports.records(society.tenant.id, member).statusRequests.single()
                    }
                }
            assertEquals("Fraud" to "Unfounded", held.reason to held.decisionReason)

            withRequestContext {
                TenantDataScope.within(society.tenant.id) {
                    transactions.executeWithoutResult {
                        erasers.forEach { eraser ->
                            eraser.erase(
                                society.tenant.id,
                                member,
                                society.approver.principal.userId,
                            )
                        }
                    }
                }
            }

            val row =
                dsl
                    .selectFrom(MEMBER_STATUS_REQUEST)
                    .where(MEMBER_STATUS_REQUEST.MEMBER_ID.eq(member))
                    .fetchSingle()
            assertEquals("[erased]" to "[erased]", row.reason to row.decisionReason)
        }

        private fun admitted(society: Society): UUID {
            val member = approved(society)
            act(society.approver, member, "admit").expect(200)
            return member
        }

        /** As the approved request of ADR 0066 leaves it. */
        private fun switchOff(organisation: UUID) {
            dsl
                .insertInto(ORGANISATION_SETTING)
                .set(ORGANISATION_SETTING.ORGANISATION_ID, organisation)
                .set(ORGANISATION_SETTING.SETTING_KEY, "require_maker_checker_for_member_status")
                .set(ORGANISATION_SETTING.SETTING_VALUE, JSONB.valueOf("\"false\""))
                .set(ORGANISATION_SETTING.VALUE_TYPE, "BOOLEAN")
                .set(ORGANISATION_SETTING.EFFECTIVE_FROM, OffsetDateTime.now())
                .set(ORGANISATION_SETTING.CREATED_AT, OffsetDateTime.now())
                .set(ORGANISATION_SETTING.UPDATED_AT, OffsetDateTime.now())
                .execute()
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

        private fun ask(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            kind: String,
            reason: String = "Reason",
            version: Long = version(member),
        ): ResultActionsDsl =
            mvc.post("${ApiPaths.MEMBERS}/$member/status-requests") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = """{"kind":"$kind","reason":"$reason","row_version":$version}"""
                with(authentication(token))
            }

        private fun step(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            request: String,
            route: String,
            reason: String? = null,
        ): ResultActionsDsl =
            act(
                token,
                member,
                "status-requests/$request/$route",
                reason,
                Attempt(requestVersion(request)),
            )

        private fun requestVersion(request: String): Long =
            checkNotNull(
                dsl
                    .select(MEMBER_STATUS_REQUEST.ROW_VERSION)
                    .from(MEMBER_STATUS_REQUEST)
                    .where(MEMBER_STATUS_REQUEST.ID.eq(UUID.fromString(request)))
                    .fetchOne(MEMBER_STATUS_REQUEST.ROW_VERSION),
            )

        private fun list(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
        ): List<JsonNode> = read(token, "$member/status-requests").required("items").toList()

        private fun queue(
            token: AppPrincipalAuthenticationToken,
            query: String = "",
        ): List<JsonNode> =
            get(token, "${ApiPaths.MEMBER_STATUS_REQUESTS}$query")
                .expect(200)
                .required("items")
                .toList()

        private fun assertCode(
            code: String,
            result: ResultActionsDsl,
            status: Int,
        ) = assertEquals(code, result.expect(status).text("code"))

        private fun notices(member: UUID): Int =
            dsl.fetchCount(
                NOTIFICATION_DISPATCH,
                NOTIFICATION_DISPATCH.RECIPIENT_ID
                    .eq(member)
                    .and(NOTIFICATION_DISPATCH.EVENT_CODE.eq(MemberEvents.SUSPENDED)),
            )
    }

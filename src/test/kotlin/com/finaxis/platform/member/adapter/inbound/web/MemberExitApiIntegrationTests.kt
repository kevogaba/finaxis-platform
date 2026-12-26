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
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_EXIT
import com.finaxis.platform.jooq.tables.references.MEMBER_EXIT_DROPPED_CANCELLATION
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_DISPATCH
import com.finaxis.platform.jooq.tables.references.ORGANISATION_SETTING
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.application.privacy.MemberDataEraser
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Full-stack proof of an exit's request, evidence and cancellation (#547, ADR 0062 W5). */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberExitApiIntegrationTests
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
        fun `a voluntary exit waits the by-law notice, and is cancelled before it ends`() {
            val society = society()
            val member = admitted(society)
            val officer = society.holder(MemberPermissions.STATUS_CHANGE)
            val other = society.holder(MemberPermissions.STATUS_CHANGE)

            assertCode(
                "member.exit_notice_date_invalid",
                ask(officer, member, "VOLUNTARY", notice(TODAY.plusDays(1))),
                422,
            )
            assertCode("member.stale", ask(officer, member, "VOLUNTARY", version = 0), 409)
            val asked = ask(officer, member, "VOLUNTARY").expect(201)
            assertEquals(setOf("id", "member_id", "status", "row_version"), asked.fields())
            assertEquals("EXITING", status(member))
            assertEquals(2, notices(member))
            assertCode("member.exit_not_allowed", ask(officer, member, "VOLUNTARY"), 409)

            val held = list(society.officer, member).single()
            assertEquals(TODAY.plusDays(NOTICE).format(DATE), held.text("effective_on"))
            assertEquals(NOTICE, held.required("days_remaining").asLong())
            assertEquals("ACTIVE", held.text("previous_status"))
            assertEquals(0, held.required("missing_evidence").size())
            val queued = queue(society.officer).single()
            assertEquals(member(member).memberNumber, queued.text("member_number"))
            assertEquals("EXITING", queued.text("member_status"))

            // The last day before the effective date, by another officer.
            dateOnly(society.tenant.id, TODAY.plusDays(NOTICE - 1))
            val withdrawn = step(other, member, asked.text("id"), "withdraw", "Stays").expect(200)

            assertEquals("WITHDRAWN", withdrawn.text("status"))
            assertEquals("ACTIVE", status(member))
            assertEquals(1, audits(society.tenant.id, "member.exit_request"))
            assertEquals(1, audits(society.tenant.id, "member.exit_withdraw"))
            assertCode(
                "member.exit_not_pending",
                step(other, member, asked.text("id"), "withdraw", "Again"),
                409,
            )
        }

        @Test
        fun `an exit cancelled in time returns the member to where they were`() {
            val society = society()
            val member = admitted(society)
            val officer = society.holder(MemberPermissions.STATUS_CHANGE)
            listOf("DORMANT", "SUSPENDED").forEach { from ->
                state(member, from)
                val asked = ask(officer, member, "VOLUNTARY").expect(201).text("id")
                assertEquals("EXITING", status(member))
                step(officer, member, asked, "withdraw", "Stays").expect(200)
                assertEquals(from, status(member))
            }
        }

        @Test
        fun `a cancellation from the effective date waits for a second person`() {
            val society = society()
            val member = admitted(society)
            val both =
                society.holder(MemberPermissions.STATUS_CHANGE, MemberPermissions.STATUS_APPROVE)
            val checker = society.holder(MemberPermissions.STATUS_APPROVE)
            val asked = ask(both, member, "VOLUNTARY").expect(201).text("id")
            dateOnly(society.tenant.id, TODAY.plusDays(NOTICE))

            assertCode(
                "member.exit_withdrawal_not_pending",
                step(checker, member, asked, "withdrawal/approve"),
                409,
            )
            val pending = step(both, member, asked, "withdraw", "Recorded in error").expect(200)

            assertEquals("REQUESTED", pending.text("status"))
            assertEquals("EXITING", status(member))
            assertEquals(1, queue(society.officer, "?withdrawal_pending=true").size)
            assertEquals(0, queue(society.officer, "?withdrawal_pending=false").size)
            assertCode(
                "member.exit_withdrawal_pending",
                step(both, member, asked, "withdraw", "Twice"),
                409,
            )
            listOf("withdrawal/approve" to null, "withdrawal/reject" to "No").forEach { act ->
                val refused = step(both, member, asked, act.first, act.second)
                assertCode("member.exit_checker_is_requester", refused, 403)
            }
            assertEquals(1, denials(society, "member.exit_withdraw"))
            assertEquals(1, denials(society, "member.exit_withdraw_reject"))
            assertCode(
                "member.exit_withdrawal_not_requester",
                step(society.holder(MemberPermissions.STATUS_CHANGE), member, asked, CANCEL),
                403,
            )
            step(both, member, asked, CANCEL).expect(200)
            assertEquals(0, queue(society.officer, "?withdrawal_pending=true").size)

            step(both, member, asked, "withdraw", "Recorded in error").expect(200)
            step(checker, member, asked, "withdrawal/reject").expect(400)
            step(checker, member, asked, "withdrawal/reject", "It is right").expect(200)
            step(both, member, asked, "withdraw", "Recorded in error").expect(200)
            val approved = step(checker, member, asked, "withdrawal/approve").expect(200)

            assertEquals("WITHDRAWN", approved.text("status"))
            assertEquals("ACTIVE", status(member))
            val row = list(society.officer, member).single()
            assertEquals("Recorded in error", row.required("withdrawal").text("reason"))
            val dropped = row.required("dropped_cancellations").toList()
            assertEquals(listOf("REJECTED", "TAKEN_BACK"), dropped.map { it.text("outcome") })
            assertEquals("It is right", dropped.first().text("rejection_reason"))
            assertEquals("Recorded in error", dropped.first().text("reason"))
            assertEquals(checker.principal.userId.toString(), row.text("decided_by"))
        }

        @Test
        fun `a death takes effect at once, and with the switch off its recorder may undo it`() {
            val society = society()
            val member = admitted(society)
            switchOff(society.tenant.id)
            val both =
                society.holder(MemberPermissions.STATUS_CHANGE, MemberPermissions.STATUS_APPROVE)
            val asked = ask(both, member, "DECEASED").expect(201).text("id")

            // Nothing is sent to a dead member.
            assertEquals(0, notices(member))
            val pending = step(both, member, asked, "withdraw", "Wrong member").expect(200)
            assertEquals("REQUESTED", pending.text("status"))
            step(both, member, asked, "withdrawal/approve").expect(200)

            assertEquals("ACTIVE", status(member))
            val audit =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.tenant.id))
                    .and(AUDIT_EVENT.ACTION.eq("member.exit_withdraw"))
                    .fetchSingle()
            assertEquals("HIGH", audit.severity)
            assertTrue("selfApproved" in checkNotNull(audit.metadataJsonb).data())
        }

        @Test
        fun `an exit takes its evidence and names what is missing`() {
            val society = society()
            val member = admitted(society)
            val officer = society.holder(MemberPermissions.STATUS_CHANGE)
            val death = ask(officer, member, "DECEASED").expect(201).text("id")
            assertEquals(listOf("DEATH_RECORD"), missing(society, member))
            assertCode(
                "member.exit_evidence_not_allowed",
                upload(officer, member, death, "SIGNED_FORM"),
                422,
            )
            assertCode("member.exit_evidence_not_allowed", resolve(officer, member, death), 422)
            val first = upload(officer, member, death, "DEATH_RECORD").expect(201)
            val second = upload(officer, member, death, "DEATH_RECORD").expect(201)

            assertEquals("SUPERSEDED", documentStatus(first.text("document_id")))
            assertEquals("CURRENT", documentStatus(second.text("document_id")))
            assertEquals(emptyList(), missing(society, member))
            step(officer, member, death, "withdraw", "Wrong member").expect(200)
            // Today's death takes effect today, so the recorder cannot undo it alone.
            assertEquals("EXITING", status(member))
            val checker = society.holder(MemberPermissions.STATUS_APPROVE)
            step(checker, member, death, "withdrawal/approve").expect(200)
            assertEquals("SUPERSEDED", documentStatus(second.text("document_id")))

            val expelled = ask(officer, member, "EXPELLED").expect(201).text("id")
            assertEquals(listOf("RESOLUTION_REFERENCE"), missing(society, member))
            resolve(officer, member, expelled).expect(200)
            assertEquals(emptyList(), missing(society, member))
            assertNotNull(list(society.officer, member).first().get("resolution_reference"))
        }

        @Test
        fun `a change to a leaver cannot replace the exit's evidence`() {
            val society = society()
            val member = admitted(society)
            val officer = society.holder(MemberPermissions.STATUS_CHANGE)
            val asked = ask(officer, member, "VOLUNTARY").expect(201).text("id")
            val evidence =
                upload(officer, member, asked, "SIGNED_FORM").expect(201).text("document_id")
            val changes = "${ApiPaths.MEMBERS}/$member/changes"
            val change =
                mvc
                    .post(changes) {
                        header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                        contentType = MediaType.APPLICATION_JSON
                        content = """{"row_version":${version(member)},"documents":true}"""
                        with(authentication(society.maker))
                    }.expect(201)
                    .text("id")

            val refused =
                mvc.post(
                    "$changes/$change/documents/SIGNED_FORM?row_version=0&replaces=$evidence",
                ) {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_PDF
                    content = "%PDF-1.7 replacement".toByteArray()
                    with(authentication(society.maker))
                }

            assertCode("member.document_replacement_invalid", refused, 422)
        }

        @Test
        fun `the signed request is asked for only when the tenant's setting is on`() {
            val society = society()
            val member = admitted(society)
            val officer = society.holder(MemberPermissions.STATUS_CHANGE)
            val asked = ask(officer, member, "VOLUNTARY").expect(201).text("id")
            assertEquals(emptyList(), missing(society, member))
            setting(society.tenant.id, "member_exit_signed_request_required", "true")
            assertEquals(listOf("SIGNED_FORM"), missing(society, member))

            upload(officer, member, asked, "SIGNED_FORM").expect(201)

            assertEquals(emptyList(), missing(society, member))
        }

        @Test
        fun `a waiting status change is decided first, and only a person can be deceased`() {
            val society = society()
            val member = admitted(society)
            val officer = society.holder(MemberPermissions.STATUS_CHANGE)
            mvc
                .post("${ApiPaths.MEMBERS}/$member/status-requests") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content =
                        """{"kind":"SUSPEND","reason":"Arrears","row_version":${version(member)}}"""
                    with(authentication(officer))
                }.expect(201)
            assertCode("member.status_request_pending", ask(officer, member, "DECEASED"), 409)

            val group = admitted(society, "19900131CD", "+255712000222")
            dsl
                .update(MEMBER)
                .set(MEMBER.MEMBER_TYPE, "GROUP")
                .where(MEMBER.ID.eq(group))
                .execute()
            assertCode("member.exit_kind_not_allowed", ask(officer, group, "DECEASED"), 422)
        }

        @Test
        fun `another branch sees and changes nothing`() {
            val society = society()
            val member = admitted(society)
            val asked =
                ask(society.holder(MemberPermissions.STATUS_CHANGE), member, "VOLUNTARY")
                    .expect(201)
                    .text("id")
            val elsewhere = seedUser("exit-elsewhere")
            val codes = arrayOf(MemberPermissions.STATUS_CHANGE, MemberPermissions.STATUS_APPROVE)
            fixture.grantBranchPermissionsWithViews(
                society.tenant.id,
                branch(society.tenant.id),
                elsewhere,
                *codes,
            )
            val remote =
                token(society.tenant.id, elsewhere, codes.toSet() + MemberPermissions.VIEW)

            get(remote, "${ApiPaths.MEMBERS}/$member/exits").expect(403)
            ask(remote, member, "VOLUNTARY").expect(403)
            step(remote, member, asked, "withdraw", "No").expect(403)
            upload(remote, member, asked, "SIGNED_FORM").expect(403)
            assertEquals(0, queue(remote).size)
            get(society.officer, "${ApiPaths.MEMBER_EXITS}?kind=LEFT").expect(400)
            assertEquals(1, queue(society.officer, "?kind=VOLUNTARY").size)
            assertEquals(0, queue(society.officer, "?kind=DECEASED").size)
        }

        @Test
        fun `an exit's text is exported, and an erasure overwrites it`() {
            val society = society()
            val member = admitted(society)
            val officer = society.holder(MemberPermissions.STATUS_CHANGE)
            val asked =
                ask(
                    officer,
                    member,
                    "EXPELLED",
                    ""","resolution_reference":"AGM-7"""",
                ).expect(201).text("id")
            step(officer, member, asked, "withdraw", "Appeal lodged").expect(200)
            val checker = society.holder(MemberPermissions.STATUS_APPROVE)
            step(checker, member, asked, "withdrawal/reject", "Not yet heard").expect(200)
            step(officer, member, asked, "withdraw", "Appeal allowed").expect(200)
            step(checker, member, asked, "withdrawal/approve").expect(200)

            val held =
                withRequestContext {
                    TenantDataScope.within(society.tenant.id) {
                        exports.records(society.tenant.id, member).exits.single()
                    }
                }
            assertEquals(
                "AGM-7" to "Appeal allowed",
                held.resolutionReference to held.withdrawalReason,
            )

            val kept = held.droppedCancellations.single()
            assertEquals("Appeal lodged" to "Not yet heard", kept.reason to kept.rejectionReason)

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
                dsl.selectFrom(MEMBER_EXIT).where(MEMBER_EXIT.MEMBER_ID.eq(member)).fetchSingle()
            assertEquals("[erased]", row.resolutionReference)
            assertNull(row.withdrawalReason)
            val erased =
                dsl
                    .selectFrom(MEMBER_EXIT_DROPPED_CANCELLATION)
                    .where(MEMBER_EXIT_DROPPED_CANCELLATION.MEMBER_ID.eq(member))
                    .fetchSingle()
            assertEquals("[erased]", erased.requestReason)
            assertEquals("[erased]", erased.rejectionReason)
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

        private fun switchOff(organisation: UUID) =
            setting(organisation, "require_maker_checker_for_member_exit_cancellation", "false")

        /** As the settings routes, or an approved request of ADR 0065, leave it. */
        private fun setting(
            organisation: UUID,
            key: String,
            value: String,
        ) {
            dsl
                .insertInto(ORGANISATION_SETTING)
                .set(ORGANISATION_SETTING.ORGANISATION_ID, organisation)
                .set(ORGANISATION_SETTING.SETTING_KEY, key)
                .set(ORGANISATION_SETTING.SETTING_VALUE, JSONB.valueOf("\"$value\""))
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
            extra: String = "",
            version: Long = version(member),
        ): ResultActionsDsl =
            mvc.post("${ApiPaths.MEMBERS}/$member/exits") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = """{"kind":"$kind","row_version":$version$extra}"""
                with(authentication(token))
            }

        private fun notice(on: java.time.LocalDate) = ""","notice_given_on":"${on.format(DATE)}""""

        private fun resolve(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            exit: String,
        ): ResultActionsDsl =
            mvc.post("${ApiPaths.MEMBERS}/$member/exits/$exit/resolution") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content =
                    """{"resolution_reference":"AGM-7","row_version":${exitVersion(exit)}}"""
                with(authentication(token))
            }

        private fun upload(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            exit: String,
            type: String,
        ): ResultActionsDsl =
            mvc.post(
                "${ApiPaths.MEMBERS}/$member/exits/$exit/documents/$type" +
                    "?row_version=${exitVersion(exit)}",
            ) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_PDF
                content = "%PDF-1.7 ${uuidV7()}".toByteArray()
                with(authentication(token))
            }

        private fun step(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            exit: String,
            route: String,
            reason: String? = null,
        ): ResultActionsDsl =
            act(token, member, "exits/$exit/$route", reason, Attempt(exitVersion(exit)))

        private fun exitVersion(exit: String): Long =
            checkNotNull(
                dsl.fetchValue(MEMBER_EXIT.ROW_VERSION, MEMBER_EXIT.ID.eq(UUID.fromString(exit))),
            )

        private fun documentStatus(document: String): String? =
            dsl.fetchValue(
                MEMBER_DOCUMENT.STATUS,
                MEMBER_DOCUMENT.ID.eq(UUID.fromString(document)),
            )

        private fun list(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
        ): List<JsonNode> = read(token, "$member/exits").required("items").toList()

        private fun missing(
            society: Society,
            member: UUID,
        ): List<String> =
            list(society.officer, member)
                .first()
                .required("missing_evidence")
                .toList()
                .map { it.asString() }

        private fun queue(
            token: AppPrincipalAuthenticationToken,
            query: String = "",
        ): List<JsonNode> =
            get(token, "${ApiPaths.MEMBER_EXITS}$query")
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
                    .and(NOTIFICATION_DISPATCH.EVENT_CODE.eq(MemberEvents.EXIT_REQUESTED)),
            )

        private companion object {
            const val NOTICE = 60L
            const val CANCEL = "withdrawal/cancel"
        }
    }

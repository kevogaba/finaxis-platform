package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_ACKNOWLEDGEMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.AcknowledgementPurpose
import com.finaxis.platform.member.AcknowledgementStatus
import com.finaxis.platform.member.MemberAcknowledgement
import com.finaxis.platform.member.MemberAcknowledgements
import com.finaxis.platform.member.RequestAcknowledgement
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.acknowledgement.MemberAcknowledgementErasure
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
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Full-stack proof of member acknowledgements and guarantor eligibility (#548, ADR 0062 W6). */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class AcknowledgementApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberApplicationApiTestSupport(
            mockMvc,
            dsl,
            apiJsonCodec,
            organisationProvisioningService,
        ) {
        @Autowired private lateinit var acknowledgements: MemberAcknowledgements

        @Autowired private lateinit var erasure: MemberAcknowledgementErasure

        @Test
        fun `a signed form counts only when a second person confirms it`() {
            val society = society()
            val member = active(society)
            val request = ask(society, member)
            val both = society.holder(MemberPermissions.CAPTURE, MemberPermissions.APPROVE)

            assertCode(
                "member.acknowledgement_no_form",
                step(both, request, "signed-form/confirm"),
                409,
            )
            val uploaded = upload(both, request).expect(200)
            assertEquals(
                setOf("id", "member_id", "status", "awaiting_confirmation", "row_version"),
                uploaded.fields(),
            )
            assertEquals("PENDING", uploaded.text("status"))
            assertTrue(uploaded.required("awaiting_confirmation").asBoolean())
            assertCode("member.acknowledgement_form_waiting", upload(both, request), 409)
            assertEquals(1, queue(society).size)
            assertCode(
                "member.acknowledgement_checker_is_recorder",
                step(both, request, "signed-form/confirm"),
                403,
            )
            assertEquals(1, denials(society, "member.acknowledgement_confirm"))

            step(society.approver, request, "signed-form/confirm").expect(200)

            val row = list(society, member).single()
            assertEquals("CONFIRMED", row.text("status"))
            assertEquals("SIGNED_FORM", row.text("method"))
            assertEquals(both.principal.userId.toString(), row.text("recorded_by"))
            assertEquals(
                society.approver.principal.userId
                    .toString(),
                row.text("confirmed_by"),
            )
            assertEquals(
                listOf(society.maker, both, society.approver).map { it.userId() },
                row.people(),
            )
            assertEquals(0, queue(society).size)
            assertCode(
                "member.acknowledgement_not_pending",
                step(both, request, "decline"),
                409,
            )
        }

        @Test
        fun `with the switch off the uploader may confirm, which is recorded HIGH`() {
            val society = society()
            val member = active(society)
            transactions.executeWithoutResult {
                settings.updateSettings(
                    society.tenant.id,
                    mapOf("require_maker_checker_for_guarantor_forms" to "false"),
                    uuidV7(),
                )
            }
            val request = ask(society, member)
            val both = society.holder(MemberPermissions.CAPTURE, MemberPermissions.APPROVE)
            upload(both, request).expect(200)

            step(both, request, "signed-form/confirm").expect(200)

            assertEquals("CONFIRMED", list(society, member).single().text("status"))
            val severity =
                dsl
                    .select(AUDIT_EVENT.SEVERITY)
                    .from(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.tenant.id))
                    .and(AUDIT_EVENT.ACTION.eq("member.acknowledgement_confirm"))
                    .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS"))
                    .fetchSingle()
                    .value1()
            assertEquals("HIGH", severity)
        }

        @Test
        fun `a returned form is destroyed and another may be uploaded`() {
            val society = society()
            val member = active(society)
            val request = ask(society, member)
            upload(society.maker, request).expect(200)

            step(society.approver, request, "signed-form/return").expect(200)

            assertEquals(listOf("REMOVED"), formStatuses(member))
            upload(society.maker, request).expect(200)
            step(society.maker, request, "decline").expect(200)
            assertEquals("DECLINED", list(society, member).single().text("status"))
            assertEquals(listOf("REMOVED", "REMOVED"), formStatuses(member))
        }

        @Test
        fun `an expired request takes no act and gives way to a successor`() {
            val society = society()
            val member = active(society)
            val request = ask(society, member)
            val subject = request.ack.subjectRef
            assertFailsWith<ConflictException> { ask(society, member, subject) }
            expire(request.ack.id)

            assertEquals("EXPIRED", list(society, member).single().text("status"))
            assertCode(
                "member.acknowledgement_expired",
                upload(society.maker, request),
                409,
            )
            assertCode(
                "member.acknowledgement_expired",
                step(society.maker, request, "cancel"),
                409,
            )
            val next = ask(society, member, subject)
            assertEquals(
                listOf("PENDING", "EXPIRED"),
                list(society, member).map { it.text("status") },
            )
            step(society.maker, next, "cancel").expect(200)
        }

        @Test
        fun `the port asks only an eligible individual and reads and cancels`() {
            val society = society()
            val member = active(society)

            val eligible = eligibility(society, member)
            assertTrue(eligible.required("eligible").asBoolean())
            val request = ask(society, member)
            assertCode(
                "member.acknowledgement_stale",
                step(society.maker, request, "cancel", rowVersion = 7),
                409,
            )
            inTenant(society) {
                assertEquals(
                    AcknowledgementStatus.PENDING,
                    acknowledgements.find(society.tenant.id, request.ack.id)?.status,
                )
                acknowledgements.cancel(
                    society.tenant.id,
                    request.ack.id,
                    society.maker.principal.userId,
                )
            }

            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "SUSPENDED")
                .where(MEMBER.ID.eq(member))
                .execute()
            val suspended = eligibility(society, member)
            assertEquals(
                listOf("NOT_ACTIVE", "SUSPENDED"),
                suspended.required("reasons").toList().map { it.asString() },
            )
            val refused = assertFailsWith<InvalidOperationException> { ask(society, member) }
            assertEquals(MemberErrors.GUARANTOR_NOT_ELIGIBLE, refused.code)
        }

        @Test
        fun `a member who is leaving guarantees nothing`() {
            val society = society()
            val member = active(society)
            val waiting = ask(society, member)
            val officer = society.holder(MemberPermissions.STATUS_CHANGE)
            send(
                officer,
                "${ApiPaths.MEMBERS}/$member/exits",
                """{"kind":"VOLUNTARY","row_version":${version(member)}}""",
            ).expect(201)

            val answer = eligibility(society, member)
            assertEquals(false, answer.required("eligible").asBoolean())
            assertEquals(
                listOf("EXITING", "NOT_ACTIVE"),
                answer.required("reasons").toList().map { it.asString() },
            )
            assertEquals(
                MemberErrors.GUARANTOR_NOT_ELIGIBLE,
                assertFailsWith<InvalidOperationException> { ask(society, member) }.code,
            )
            assertCode(MemberErrors.GUARANTOR_NOT_ELIGIBLE, upload(society.maker, waiting), 422)
            // What was asked before the exit can still be taken back.
            step(society.maker, waiting, "cancel").expect(200)
        }

        @Test
        fun `erasure withdraws what is pending`() {
            val society = society()
            val member = active(society)
            ask(society, member)

            inTenant(society) {
                transactions.executeWithoutResult {
                    erasure.erase(society.tenant.id, member, society.maker.principal.userId)
                }
            }

            assertEquals("CANCELLED", list(society, member).single().text("status"))
        }

        private inner class Asked(
            val ack: MemberAcknowledgement,
        )

        private fun active(society: Society): UUID {
            val member = approved(society)
            act(society.approver, member, "admit").expect(200)
            return member
        }

        private fun <T> inTenant(
            society: Society,
            block: () -> T,
        ): T = withRequestContext { TenantDataScope.within(society.tenant.id) { block() } }

        private fun ask(
            society: Society,
            member: UUID,
            subject: UUID = uuidV7(),
        ): Asked =
            inTenant(society) {
                Asked(
                    acknowledgements.request(
                        RequestAcknowledgement(
                            society.tenant.id,
                            member,
                            AcknowledgementPurpose.GUARANTEE,
                            subject,
                            Instant.now().plus(Duration.ofDays(2)),
                            society.maker.principal.userId,
                        ),
                    ),
                )
            }

        private fun expire(id: UUID) {
            database.ownerDsl
                .update(MEMBER_ACKNOWLEDGEMENT)
                .set(MEMBER_ACKNOWLEDGEMENT.EXPIRES_AT, OffsetDateTime.now().minusSeconds(1))
                .where(MEMBER_ACKNOWLEDGEMENT.ID.eq(id))
                .execute()
        }

        private fun rowVersion(id: UUID): Long =
            checkNotNull(
                dsl.fetchValue(
                    MEMBER_ACKNOWLEDGEMENT.ROW_VERSION,
                    MEMBER_ACKNOWLEDGEMENT.ID.eq(id),
                ),
            )

        private fun path(request: Asked) =
            "${ApiPaths.MEMBERS}/${request.ack.memberId}/acknowledgements/${request.ack.id}"

        private fun upload(
            token: AppPrincipalAuthenticationToken,
            request: Asked,
        ): ResultActionsDsl =
            mockMvc.post(
                "${path(request)}/signed-form?row_version=${rowVersion(request.ack.id)}",
            ) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_PDF
                content = "%PDF-1.7 signed form".toByteArray()
                with(authentication(token))
            }

        private fun step(
            token: AppPrincipalAuthenticationToken,
            request: Asked,
            route: String,
            rowVersion: Long = rowVersion(request.ack.id),
        ): ResultActionsDsl =
            mockMvc.post("${path(request)}/$route") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = """{"row_version":$rowVersion}"""
                with(authentication(token))
            }

        private fun list(
            society: Society,
            member: UUID,
        ): List<JsonNode> =
            read(society.officer, "$member/acknowledgements").required("items").toList()

        private fun queue(society: Society): List<JsonNode> =
            get(society.officer, ApiPaths.MEMBER_ACKNOWLEDGEMENTS)
                .expect(200)
                .required("items")
                .toList()

        private fun eligibility(
            society: Society,
            member: UUID,
        ): JsonNode = read(society.officer, "$member/guarantor-eligibility")

        private fun formStatuses(member: UUID): List<String> =
            dsl
                .select(MEMBER_DOCUMENT.STATUS)
                .from(MEMBER_DOCUMENT)
                .where(MEMBER_DOCUMENT.MEMBER_ID.eq(member))
                .and(MEMBER_DOCUMENT.DOCUMENT_TYPE.eq("GUARANTOR_FORM"))
                .orderBy(MEMBER_DOCUMENT.ID)
                .fetch(MEMBER_DOCUMENT.STATUS)
                .map { checkNotNull(it) }

        private fun assertCode(
            code: String,
            result: ResultActionsDsl,
            status: Int,
        ) = assertEquals(code, result.expect(status).text("code"))
    }

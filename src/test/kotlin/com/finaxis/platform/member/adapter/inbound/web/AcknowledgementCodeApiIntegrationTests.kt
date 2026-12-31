package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.jobs.JobStepGuard
import com.finaxis.platform.common.messaging.RecipientDirectory
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_ACKNOWLEDGEMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_DISPATCH
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.AcknowledgementPurpose
import com.finaxis.platform.member.MemberAcknowledgement
import com.finaxis.platform.member.MemberAcknowledgements
import com.finaxis.platform.member.RequestAcknowledgement
import com.finaxis.platform.member.application.acknowledgement.AcknowledgementCodes
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.notifications.application.dispatch.MemberMessageSender
import com.finaxis.platform.notifications.application.dispatch.NotificationDispatchStore
import com.finaxis.platform.notifications.application.port.outbound.email.EmailGateway
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsGateway
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsReceipt
import com.finaxis.platform.notifications.application.template.NotificationTemplateResolver
import org.jooq.DSLContext
import org.jooq.TableField
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Full-stack proof of the SMS code of a member acknowledgement (#548b, ADR 0062 W6). */
@Import(PostgresTestConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class AcknowledgementCodeApiIntegrationTests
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

        @Autowired private lateinit var dispatches: NotificationDispatchStore

        @Autowired private lateinit var recipients: RecipientDirectory

        @Autowired private lateinit var templates: NotificationTemplateResolver

        @Autowired private lateinit var codes: AcknowledgementCodes

        private val texts = mutableListOf<String>()

        @Test
        fun `the code texted confirms the request once`() {
            val society = society()
            val member = active(society)
            val request = ask(society, member)
            assertTrue(list(society, member).single().required("sms_available").asBoolean())
            assertCode("member.acknowledgement_no_code", confirm(society, request, "123456"), 409)

            val code = send(society, request).single()

            val row = row(request.id)
            assertEquals(32, row.codeHmac?.size)
            assertEquals(1, row.codesSent)
            val version = checkNotNull(row.rowVersion)
            assertCode(
                "member.acknowledgement_code_wrong",
                confirm(society, request, other(code)),
                422,
            )
            assertEquals(1, row(request.id).failedAttempts)
            assertEquals(version, row(request.id).rowVersion)

            val confirmed = confirm(society, request, code).expect(200)

            assertEquals("CONFIRMED", confirmed.text("status"))
            val after = row(request.id)
            assertEquals("SMS_CODE", after.method)
            assertNull(after.codeHmac)
            assertNull(after.confirmedBy)
            assertCode("member.acknowledgement_not_pending", confirm(society, request, code), 409)
            assertFalse(
                dsl
                    .select(AUDIT_EVENT.METADATA_JSONB)
                    .from(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.tenant.id))
                    .and(AUDIT_EVENT.ACTION.like("member.acknowledgement%"))
                    .fetch()
                    .any { "\"$code\"" in it.value1()?.data().orEmpty() },
            )
        }

        @Test
        fun `five tries end a code and another code starts again`() {
            val society = society()
            val member = active(society)
            val request = ask(society, member)
            val first = send(society, request).single()
            repeat(AcknowledgementCodes.MAX_ATTEMPTS) {
                assertCode(
                    "member.acknowledgement_code_wrong",
                    confirm(society, request, other(first)),
                    422,
                )
            }
            assertCode(
                "member.acknowledgement_code_exhausted",
                confirm(society, request, first),
                409,
            )

            step(society, request, "resend").expect(200)

            assertEquals(0, row(request.id).failedAttempts)
            assertCode("member.acknowledgement_no_code", confirm(society, request, first), 409)
            val second = send(society, request).last()
            confirm(society, request, second).expect(200)
        }

        @Test
        fun `parallel guesses take no more tries than the code has`() {
            val society = society()
            val member = active(society)
            val request = ask(society, member)
            val code = send(society, request).single()
            val tokens = List(PARALLEL) { capturer(society) }
            val pool = Executors.newFixedThreadPool(PARALLEL)

            val answers =
                try {
                    tokens
                        .map { token ->
                            CompletableFuture.supplyAsync(
                                {
                                    List(3) {
                                        confirm(token, request, other(code), 0)
                                            .andReturn()
                                            .response.status
                                    }
                                },
                                pool,
                            )
                        }.flatMap { it.join() }
                } finally {
                    pool.shutdown()
                }

            assertEquals(AcknowledgementCodes.MAX_ATTEMPTS, answers.count { it == 422 })
            assertEquals(
                PARALLEL * 3 - AcknowledgementCodes.MAX_ATTEMPTS,
                answers.count { it == 409 },
            )
            assertEquals(AcknowledgementCodes.MAX_ATTEMPTS, row(request.id).failedAttempts)
        }

        @Test
        fun `only the latest send mints, and a retry of it ends the code before`() {
            val society = society()
            val member = active(society)
            val request = ask(society, member)
            val stale = dispatchIds(request).single()
            step(society, request, "resend").expect(200)

            deliver(society, stale)

            assertEquals(emptyList(), texts)
            assertNull(row(request.id).codeHmac)
            assertEquals("SKIPPED", dispatchStatus(stale))
            val latest = dispatchIds(request).last()
            deliver(society, latest)
            // The job run again as if its step were never recorded: a second text, one live code.
            database.ownerDsl
                .update(NOTIFICATION_DISPATCH)
                .set(NOTIFICATION_DISPATCH.STATUS, "PENDING")
                .where(NOTIFICATION_DISPATCH.ID.eq(latest))
                .execute()
            deliver(society, latest)
            val (before, now) = texts.map(::codeIn)
            if (before != now) {
                assertCode(
                    "member.acknowledgement_code_wrong",
                    confirm(society, request, before),
                    422,
                )
            }
            confirm(society, request, now).expect(200)
        }

        @Test
        fun `a request is texted five codes and no more`() {
            val society = society()
            val member = active(society)
            val request = ask(society, member)
            repeat(AcknowledgementCodes.MAX_CODES - 1) {
                step(society, request, "resend").expect(200)
            }

            assertCode(
                "member.acknowledgement_code_limit",
                step(society, request, "resend"),
                409,
            )
            assertEquals(AcknowledgementCodes.MAX_CODES, dispatchIds(request).size)
        }

        @Test
        fun `an expired code or request confirms nothing`() {
            val society = society()
            val member = active(society)
            val request = ask(society, member)
            val code = send(society, request).single()
            set(request.id, MEMBER_ACKNOWLEDGEMENT.CODE_EXPIRES_AT, OffsetDateTime.now())

            assertCode(
                "member.acknowledgement_code_expired",
                confirm(society, request, code),
                409,
            )
            assertEquals(0, row(request.id).failedAttempts)

            set(
                request.id,
                MEMBER_ACKNOWLEDGEMENT.CODE_EXPIRES_AT,
                OffsetDateTime.now().plusMinutes(5),
            )
            set(request.id, MEMBER_ACKNOWLEDGEMENT.EXPIRES_AT, OffsetDateTime.now())
            assertCode("member.acknowledgement_expired", confirm(society, request, code), 409)
            assertCode("member.acknowledgement_expired", step(society, request, "resend"), 409)
        }

        @Test
        fun `a member who may no longer guarantee cannot confirm`() {
            val society = society()
            val member = active(society)
            val request = ask(society, member)
            val code = send(society, request).single()
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "SUSPENDED")
                .where(MEMBER.ID.eq(member))
                .execute()

            assertCode("member.guarantor_not_eligible", confirm(society, request, code), 422)
            assertCode("member.guarantor_not_eligible", step(society, request, "resend"), 422)
            assertEquals("PENDING", row(request.id).status)
        }

        @Test
        fun `with no phone no code is asked for and staff are told`() {
            val society = society()
            val member = active(society)
            database.ownerDsl
                .update(MEMBER_IDENTIFIER)
                .set(MEMBER_IDENTIFIER.SUPERSEDED_AT, OffsetDateTime.now())
                .set(MEMBER_IDENTIFIER.IS_LIVE, false)
                .where(MEMBER_IDENTIFIER.MEMBER_ID.eq(member))
                .and(MEMBER_IDENTIFIER.IDENTIFIER_TYPE.eq("PHONE"))
                .execute()

            val request = ask(society, member)

            assertFalse(
                list(society, member).single().required("sms_available").asBoolean(),
            )
            assertEquals(emptyList(), dispatchIds(request))
            assertCode(
                "member.acknowledgement_sms_unavailable",
                step(society, request, "resend"),
                409,
            )
        }

        private fun active(society: Society): UUID {
            val member = approved(society)
            act(society.approver, member, "admit").expect(200)
            return member
        }

        private fun ask(
            society: Society,
            member: UUID,
        ): MemberAcknowledgement =
            withRequestContext {
                TenantDataScope.within(society.tenant.id) {
                    acknowledgements.request(
                        RequestAcknowledgement(
                            society.tenant.id,
                            member,
                            AcknowledgementPurpose.GUARANTEE,
                            uuidV7(),
                            Instant.now().plus(Duration.ofDays(2)),
                            society.maker.principal.userId,
                        ),
                    )
                }
            }

        private fun dispatchIds(request: MemberAcknowledgement): List<UUID> =
            dsl
                .select(NOTIFICATION_DISPATCH.ID)
                .from(NOTIFICATION_DISPATCH)
                .where(NOTIFICATION_DISPATCH.SUBJECT_ID.eq(request.id))
                .orderBy(NOTIFICATION_DISPATCH.ID)
                .fetch(NOTIFICATION_DISPATCH.ID)
                .map { checkNotNull(it) }

        private fun dispatchStatus(id: UUID): String? =
            dsl.fetchValue(NOTIFICATION_DISPATCH.STATUS, NOTIFICATION_DISPATCH.ID.eq(id))

        /** Runs the send of one dispatch with a gateway that keeps the text. */
        private fun deliver(
            society: Society,
            dispatchId: UUID,
        ) {
            val gateway =
                SmsGateway {
                    texts += it.text
                    SmsReceipt(null)
                }
            MemberMessageSender(
                dispatches,
                recipients,
                templates,
                gateway,
                mock<EmailGateway>(),
                listOf(codes),
                emptyList(),
            ) { true }
                .send(society.tenant.id, dispatchId, JobStepGuard { _, action -> action() })
        }

        /** Sends what waits, and answers the codes texted so far. */
        private fun send(
            society: Society,
            request: MemberAcknowledgement,
        ): List<String> {
            deliver(society, dispatchIds(request).last())
            return texts.map(::codeIn)
        }

        private fun codeIn(text: String): String =
            checkNotNull(Regex("(?<![0-9])[0-9]{6}(?![0-9])").find(text)).value

        private fun other(code: String): String = if (code == "000000") "000001" else "000000"

        private fun capturer(society: Society): AppPrincipalAuthenticationToken =
            society.holder(MemberPermissions.CAPTURE)

        private fun row(id: UUID) =
            checkNotNull(
                dsl.fetchOne(MEMBER_ACKNOWLEDGEMENT, MEMBER_ACKNOWLEDGEMENT.ID.eq(id)),
            )

        private fun <T> set(
            id: UUID,
            field: TableField<*, T>,
            value: T,
        ) {
            database.ownerDsl
                .update(MEMBER_ACKNOWLEDGEMENT)
                .set(field, value)
                .where(MEMBER_ACKNOWLEDGEMENT.ID.eq(id))
                .execute()
        }

        private fun path(request: MemberAcknowledgement) =
            "${ApiPaths.MEMBERS}/${request.memberId}/acknowledgements/${request.id}"

        private fun confirm(
            society: Society,
            request: MemberAcknowledgement,
            code: String,
        ): ResultActionsDsl =
            confirm(society.maker, request, code, checkNotNull(row(request.id).rowVersion))

        private fun confirm(
            token: AppPrincipalAuthenticationToken,
            request: MemberAcknowledgement,
            code: String,
            rowVersion: Long,
        ): ResultActionsDsl =
            postJson(
                token,
                "${path(request)}/confirm",
                """{"row_version":$rowVersion,"code":"$code"}""",
            )

        private fun step(
            society: Society,
            request: MemberAcknowledgement,
            route: String,
        ): ResultActionsDsl =
            postJson(
                society.maker,
                "${path(request)}/$route",
                """{"row_version":${row(request.id).rowVersion}}""",
            )

        private fun postJson(
            token: AppPrincipalAuthenticationToken,
            url: String,
            body: String,
        ): ResultActionsDsl =
            mockMvc.post(url) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = body
                with(authentication(token))
            }

        private fun list(
            society: Society,
            member: UUID,
        ): List<JsonNode> =
            read(society.officer, "$member/acknowledgements").required("items").toList()

        private fun assertCode(
            code: String,
            result: ResultActionsDsl,
            status: Int,
        ) = assertEquals(code, result.expect(status).text("code"))

        private companion object {
            const val PARALLEL = 4
        }
    }

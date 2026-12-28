package com.finaxis.platform.member.adapter.inbound.web

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.IThrowableProxy
import ch.qos.logback.core.read.ListAppender
import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.TestcontainersConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.KYC_REVIEW
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.MEMBER_IMPORT_BATCH
import com.finaxis.platform.jooq.tables.references.MEMBER_STATUS_REQUEST
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.notifications.application.port.outbound.email.EmailGateway
import com.finaxis.platform.notifications.application.port.outbound.email.EmailMessage
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsGateway
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsMessage
import com.finaxis.platform.notifications.application.port.outbound.sms.SmsReceipt
import com.finaxis.platform.snapshot
import io.micrometer.core.instrument.MeterRegistry
import org.awaitility.Awaitility.await
import org.jooq.DSLContext
import org.jooq.JSONB
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.annotation.DirtiesContext
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The E2 privacy check (#550): distinctive values are driven through the member flows, the refusals
 * and the background jobs, then searched for in every table, the metrics and the logs.
 *
 * Two assertions. The permanent and operational records (audit, change log, transition log, outbox,
 * jobs, idempotency records, message dispatches, metrics, logs) hold none of them. Every table
 * that does hold one as text is listed in [PLAINTEXT_BY_DESIGN] with what it holds, so a new
 * plaintext copy fails here. Encrypted columns are also searched for the bytes of a value.
 */
@Import(TestcontainersConfiguration::class, DocumentStorageTestConfiguration::class)
@SpringBootTest(
    properties = [
        "jobrunr.background-job-server.enabled=true",
        "jobrunr.background-job-server.poll-interval-in-seconds=5",
        "jobrunr.dashboard.enabled=false",
        "finaxis.email.enabled=true",
    ],
)
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MemberPrivacySweepIntegrationTests
    @Autowired
    constructor(
        private val mvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberExitApiTestSupport(mvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @MockitoBean private lateinit var sms: SmsGateway

        @MockitoBean private lateinit var email: EmailGateway

        @Autowired private lateinit var meters: MeterRegistry

        @Autowired private lateinit var context: ApplicationContext

        @Autowired private lateinit var shareDatabase: IsolatedPostgresDatabase

        private val logs = ListAppender<ILoggingEvent>()

        private val rootLogger =
            LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger

        @BeforeEach
        fun captureLogs() {
            logs.start()
            rootLogger.addAppender(logs)
            doReturn(SmsReceipt("ref")).whenever(sms).send(any())
            // A provider whose error repeats the address and the text: neither may be kept.
            doAnswer {
                val message = it.getArgument<EmailMessage>(0)
                error("Rejected ${message.recipientEmail}: ${message.content?.text}")
            }.whenever(email).send(any())
        }

        @AfterEach
        fun releaseLogs() {
            rootLogger.detachAppender(logs)
        }

        @Test
        fun `no record, metric or log keeps a member's personal data`() {
            val society = society(refreshMonths = 12)
            val member = applicant(society)
            refusals(society, member)
            act(society.verifier, member, "complete-verification").expect(200)
            act(society.approver, member, "approve").expect(200)
            act(society.approver, member, "admit").expect(200)
            changes(society, member)
            kycReview(society, member)
            suspension(society, member)
            privacyRequests(society, member)
            exit(society, member)
            returnedAndRejected(society)
            imports(society)
            val shares = PrivacySweepShares(context, dsl, shareDatabase, mvc, apiJsonCodec)
            val eraseShares = shares.drive()
            val deposits = PrivacySweepDeposits(context, dsl, shareDatabase, mvc, apiJsonCodec)
            val eraseDeposits = deposits.drive()
            settle()

            val sent = argumentCaptor<SmsMessage>()
            verify(sms, atLeastOnce()).send(sent.capture())
            assertTrue(sent.allValues.any { FIRST in it.text }, "no message named the member")

            val found = sweep()
            assertEquals(emptyMap(), found.filterKeys { it in NEVER }, "personal data is kept")
            assertEquals(
                PLAINTEXT_BY_DESIGN.mapValues { it.value.toSortedSet() },
                found.filterKeys { it !in NEVER },
            )

            eraseShares()
            eraseDeposits()
            val erased =
                sweep().keys.filter {
                    it.startsWith("public.share_") || it.startsWith("public.deposit_")
                }
            assertEquals(emptyList(), erased, "erasure left what was typed about an account")

            plant()
            val planted = sweep()
            assertTrue("planted" in planted.getValue("public.audit_event"), "$planted")
            assertTrue("planted" in planted.getValue("logs"))
            assertTrue("planted" in planted.getValue("metrics"))
            assertTrue("planted-bytes" in planted.getValue("public.audit_event"))
        }

        // ---- the flows ----

        private fun applicant(society: Society): UUID {
            val member =
                captureId(
                    society.maker,
                    """{"member_type":"INDIVIDUAL","home_branch_id":"${society.branch}",
                        "person":{"first_name":"$FIRST","last_name":"$LAST"}}""",
                )
            amend(
                society.maker,
                "$member",
                """{"row_version":${version(member)},"home_branch_id":"${society.branch}",
                    "person":{"first_name":"$FIRST","middle_name":"$MIDDLE","last_name":"$LAST",
                    "date_of_birth":"$BORN","place_of_birth":"$BIRTHPLACE","gender":"FEMALE",
                    "marital_status":"SINGLE","occupation":"$OCCUPATION"},
                    "addresses":[{"address_type":"PHYSICAL","line1":"$STREET",
                    "locality":"$LOCALITY","country_code":"KE"}]}""",
            ).expect(200)
            identifiers(
                society,
                member,
                "NATIONAL_ID" to NATIONAL_ID,
                "PHONE" to PHONE_NUMBER,
                "TAX_ID" to "A$NATIONAL_ID",
                "EMAIL" to EMAIL,
            )
            amend(
                society.maker,
                "$member/related-parties",
                """{"row_version":${version(member)},"related_parties":[
                    {"relation_kind":"NEXT_OF_KIN","full_name":"$KIN","relationship":"Sister",
                    "contact":"$KIN_PHONE"},
                    {"relation_kind":"NOMINEE","full_name":"$NOMINEE","relationship":"Son",
                    "contact":"$NOMINEE_PHONE","allocation_percent":"100.00",
                    "date_of_birth":"01-01-1990","identification_type":"NATIONAL_ID",
                    "identification_number":"$NOMINEE_ID"}]}""",
            ).expect(200)
            employ(society, member)
            society.rules.documents.forEach { document(society, member, it) }
            pay(society, member)
            consentToProcessing(society, member)
            submit(society, member).expect(200)
            return member
        }

        private fun employ(
            society: Society,
            member: UUID,
        ) {
            val registry =
                Registry(
                    society.tenant.id,
                    society.holder(MemberPermissions.EMPLOYER_MANAGE),
                    society.holder(MemberPermissions.EMPLOYER_APPROVE),
                )
            val employer = approved(registry, "ACME", "Acme Mills", "ACM")
            replace(
                society.maker,
                member,
                employments(version(member), employment(employer, PAYROLL, "01-01-2021")),
            ).expect(200)
        }

        private fun pay(
            society: Society,
            member: UUID,
        ) {
            val proof =
                checkNotNull(
                    dsl.fetchValue(
                        MEMBER_DOCUMENT.ID,
                        MEMBER_DOCUMENT.MEMBER_ID
                            .eq(member)
                            .and(MEMBER_DOCUMENT.DOCUMENT_TYPE.eq("PROOF_OF_PAYMENT")),
                    ),
                )
            mvc
                .patch("${ApiPaths.MEMBERS}/$member/documents/$proof") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content =
                        """{"row_version":${version(member)},"payment_reference":"$PAYMENT"}"""
                    with(authentication(society.maker))
                }.expect(200)
        }

        /** A duplicate, a mistyped document, and the captor deciding their own application. */
        private fun refusals(
            society: Society,
            member: UUID,
        ) {
            val twin = complete(society, "88000000000001", "+255712000901")
            identifiers(
                society,
                twin,
                "NATIONAL_ID" to NATIONAL_ID,
                "PHONE" to PHONE_NUMBER,
                "TAX_ID" to "A$NATIONAL_ID",
            )
            submit(society, twin).expect(409)
            val number =
                checkNotNull(
                    dsl.fetchValue(
                        MEMBER_IDENTIFIER.ID,
                        MEMBER_IDENTIFIER.MEMBER_ID
                            .eq(member)
                            .and(MEMBER_IDENTIFIER.IDENTIFIER_TYPE.eq("NATIONAL_ID")),
                    ),
                )
            mvc
                .post("${ApiPaths.MEMBERS}/$member/identifiers/$number/verifications") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content =
                        """{"row_version":${version(member)},"outcome":"VERIFIED",
                            "document_number":"$MISTYPED","document_seen":"NATIONAL_ID_CARD"}"""
                    with(authentication(society.verifier))
                }.andReturn()
                .response
                .let { assertTrue(it.status >= 400, it.contentAsString) }
            verifyAll(society, member, nationalId = NATIONAL_ID)
            act(society.maker, member, "approve").andReturn().response.let {
                assertEquals(403, it.status)
            }
        }

        private fun changes(
            society: Society,
            member: UUID,
        ) {
            val checker = society.holder(MemberPermissions.CHANGE_APPROVE)
            val moved =
                propose(
                    society,
                    member,
                    """"addresses":[{"address_type":"PHYSICAL","line1":"$NEW_STREET",
                        "locality":"$LOCALITY","country_code":"KE"}]""",
                )
            decide(checker, member, "changes/$moved/approve", """{"row_version":0}""", 200)

            val renamed =
                propose(
                    society,
                    member,
                    """"identity":{"person":{"first_name":"$FIRST","middle_name":"$MIDDLE",
                        "last_name":"$NEW_LAST","date_of_birth":"$BORN","gender":"FEMALE",
                        "marital_status":"SINGLE","occupation":"$OCCUPATION"}}""",
                )
            decide(
                checker,
                member,
                "changes/$renamed/reject",
                """{"row_version":0,"reason":"$CHANGE_REASON"}""",
                200,
            )
            newPhone(society, member, checker)
        }

        private fun newPhone(
            society: Society,
            member: UUID,
            checker: AppPrincipalAuthenticationToken,
        ) {
            val phone =
                propose(
                    society,
                    member,
                    """"identifiers":[
                        {"identifier_type":"NATIONAL_ID","value":"$NATIONAL_ID"},
                        {"identifier_type":"PHONE","value":"$NEW_PHONE_NUMBER"},
                        {"identifier_type":"TAX_ID","value":"A$NATIONAL_ID"},
                        {"identifier_type":"EMAIL","value":"$EMAIL"}],"documents":true""",
                )
            mvc
                .post(
                    "${ApiPaths.MEMBERS}/$member/changes/$phone/documents/SIGNED_FORM" +
                        "?row_version=0",
                ) {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_PDF
                    content = "%PDF-1.7 request".toByteArray()
                    with(authentication(society.maker))
                }.andReturn()
                .response
                .let { assertEquals(201, it.status, it.contentAsString) }
            decide(
                checker,
                member,
                "changes/$phone/approve",
                """{"row_version":1,"confirmations":[
                    {"identifier_type":"PHONE","value":"$MISTYPED_PHONE"}]}""",
                422,
            )
            decide(
                checker,
                member,
                "changes/$phone/approve",
                """{"row_version":1,"confirmations":[
                    {"identifier_type":"PHONE","value":"$NEW_PHONE_NUMBER"}]}""",
                200,
            )
        }

        private fun propose(
            society: Society,
            member: UUID,
            sections: String,
        ): String =
            send(
                society.maker,
                "${ApiPaths.MEMBERS}/$member/changes",
                """{"row_version":${version(member)},$sections}""",
            ).expect(201).text("id")

        private fun decide(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            route: String,
            body: String,
            status: Int,
        ) {
            send(token, "${ApiPaths.MEMBERS}/$member/$route", body).expect(status)
        }

        private fun kycReview(
            society: Society,
            member: UUID,
        ) {
            val review =
                checkNotNull(
                    dsl.fetchValue(KYC_REVIEW.ID, KYC_REVIEW.MEMBER_ID.eq(member)),
                )
            val checker = society.holder(MemberPermissions.CHANGE_APPROVE)
            val base = "kyc-reviews/$review"
            val version = {
                checkNotNull(dsl.fetchValue(KYC_REVIEW.ROW_VERSION, KYC_REVIEW.ID.eq(review)))
            }
            act(society.maker, member, "$base/submit", attempt = Attempt(version())).expect(200)
            act(checker, member, "$base/return", KYC_REASON, Attempt(version())).expect(200)
            act(society.maker, member, "$base/submit", attempt = Attempt(version())).expect(200)
            act(checker, member, "$base/approve", attempt = Attempt(version())).expect(200)
        }

        private fun suspension(
            society: Society,
            member: UUID,
        ) {
            val asker = society.holder(MemberPermissions.STATUS_CHANGE)
            val approver = society.holder(MemberPermissions.STATUS_APPROVE)
            val ask = {
                send(
                    asker,
                    "${ApiPaths.MEMBERS}/$member/status-requests",
                    """{"kind":"SUSPEND","reason":"$SUSPEND_REASON",
                        "row_version":${version(member)}}""",
                ).expect(201).text("id")
            }
            val versionOf = { request: String ->
                checkNotNull(
                    dsl.fetchValue(
                        MEMBER_STATUS_REQUEST.ROW_VERSION,
                        MEMBER_STATUS_REQUEST.ID.eq(UUID.fromString(request)),
                    ),
                )
            }
            val first = ask()
            act(
                approver,
                member,
                "status-requests/$first/reject",
                REJECT_REASON,
                Attempt(versionOf(first)),
            ).expect(200)
            val second = ask()
            act(
                approver,
                member,
                "status-requests/$second/approve",
                attempt = Attempt(versionOf(second)),
            ).expect(200)
        }

        private fun privacyRequests(
            society: Society,
            member: UUID,
        ) {
            val officer = officer(society.tenant.id)
            val access = request(officer, member, "ACCESS").expect(201).text("id")
            get(officer, "${ApiPaths.DATA_SUBJECT_REQUESTS}/$access/export")
                .andReturn()
                .response
                .let {
                    assertEquals(200, it.status)
                    assertTrue(FIRST in it.contentAsString, "the export holds the member's data")
                }
            val objection = request(officer, member, "OBJECTION").expect(201).text("id")
            post(officer, "$objection/refuse", """{"reason":"$REFUSAL_REASON"}""").expect(200)
        }

        private fun request(
            officer: AppPrincipalAuthenticationToken,
            member: UUID,
            kind: String,
        ) = open(officer, member, kind, TODAY, TODAY.plusDays(20))

        private fun exit(
            society: Society,
            member: UUID,
        ) {
            val officer =
                society.holder(MemberPermissions.STATUS_CHANGE, MemberPermissions.EXIT_APPROVE)
            val expelled = ask(officer, member, "EXPELLED").expect(201).text("id")
            send(
                officer,
                "${ApiPaths.MEMBERS}/$member/exits/$expelled/resolution",
                """{"resolution_reference":"$RESOLUTION",
                    "row_version":${exitVersion(expelled)}}""",
            ).expect(200)
            // An expulsion takes effect at once, so taking it back needs a second person.
            step(officer, member, expelled, "withdraw", WITHDRAWAL_REASON).expect(200)
            step(
                society.holder(MemberPermissions.EXIT_APPROVE),
                member,
                expelled,
                "withdrawal/approve",
            ).expect(200)
            val death = ask(officer, member, "DECEASED").expect(201).text("id")
            upload(officer, member, death, "DEATH_RECORD").expect(201)
            step(society.holder(MemberPermissions.EXIT_APPROVE), member, death, "complete")
                .expect(200)
        }

        private fun returnedAndRejected(society: Society) {
            val returned = underReview(society, "88000000000002", "+255712000902")
            act(society.approver, returned, "return", RETURN_REASON).expect(200)
            val rejected = underReview(society, "88000000000003", "+255712000903")
            act(society.approver, rejected, "reject", REJECTION_REASON).expect(200)
            val officer = officer(society.tenant.id)
            val approver = officer(society.tenant.id)
            val erasure = request(officer, rejected, "ERASURE").expect(201).text("id")
            approve(approver, erasure, MISTYPED_NAME).expect(422)
            approve(approver, erasure, confirmationFor(erasure)).expect(200)
        }

        private fun imports(society: Society) {
            val maker = society.holder(MemberPermissions.IMPORT)
            val checker = society.holder(MemberPermissions.IMPORT_APPROVE)
            val code =
                checkNotNull(
                    dsl.fetchValue(
                        BRANCH.BRANCH_CODE,
                        BRANCH.ID
                            .eq(society.branch),
                    ),
                )
            val person = "INDIVIDUAL,ACTIVE,$code,01-02-2020,"
            val broken =
                """
                MEMBER,L-1,INDIVIDUAL,ACTIVE,NOWHERE,01-02-2020,,$IMPORTED,,$LAST
                IDENTIFIER,L-1,NATIONAL_ID,$IMPORTED_ID
                """.trimIndent()
            val refused = upload(maker, broken)
            awaitStatus(refused, "INVALID")

            val sound =
                """
                MEMBER,L-2,$person,$IMPORTED,,$LAST,,15-03-1985
                IDENTIFIER,L-2,NATIONAL_ID,$IMPORTED_ID
                IDENTIFIER,L-2,PHONE,$IMPORTED_PHONE
                ADDRESS,L-2,PHYSICAL,$STREET,,$LOCALITY,,,TZ
                RELATED_PARTY,L-2,NEXT_OF_KIN,$KIN,Sister
                EMPLOYMENT,L-2,ACME,$IMPORTED_PAYROLL,01-01-2021
                """.trimIndent()
            val applied = upload(maker, sound)
            awaitStatus(applied, "PENDING")
            send(
                checker,
                "${ApiPaths.MEMBER_IMPORTS}/$applied/approve",
                """{"row_version":${importVersion(applied)}}""",
            ).expect(200)
            awaitStatus(applied, "APPLIED")
        }

        private fun upload(
            token: AppPrincipalAuthenticationToken,
            file: String,
        ): String =
            mvc
                .post(ApiPaths.MEMBER_IMPORTS) {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType("text", "csv")
                    content = file.toByteArray()
                    with(authentication(token))
                }.expect(201)
                .text("id")

        private fun importVersion(id: String): Long =
            checkNotNull(
                dsl.fetchValue(
                    MEMBER_IMPORT_BATCH.ROW_VERSION,
                    MEMBER_IMPORT_BATCH.ID.eq(UUID.fromString(id)),
                ),
            )

        private fun awaitStatus(
            id: String,
            status: String,
        ) {
            await().atMost(WAIT, TimeUnit.SECONDS).untilAsserted {
                assertEquals(
                    status,
                    dsl.fetchValue(
                        MEMBER_IMPORT_BATCH.STATUS,
                        MEMBER_IMPORT_BATCH.ID.eq(UUID.fromString(id)),
                    ),
                )
            }
        }

        /** Every outbox record dispatched and every queued job run, the failing ones included. */
        private fun settle() {
            await().atMost(WAIT, TimeUnit.SECONDS).untilAsserted {
                val waiting =
                    dsl
                        .fetchValue(
                            "SELECT (SELECT count(*) FROM platform_runtime.outbox_record " +
                                "WHERE status = 'NEW') + (SELECT count(*) " +
                                "FROM platform_runtime.jobrunr_jobs " +
                                "WHERE state IN ('ENQUEUED', 'PROCESSING'))",
                        ).toString()
                assertEquals("0", waiting)
            }
            assertTrue(
                dsl.fetchExists(
                    dsl
                        .selectOne()
                        .from("public.notification_dispatch")
                        .where("channel = 'EMAIL' AND failure_code IS NOT NULL"),
                ),
                "no send failed, so failure handling was not exercised",
            )
        }

        // ---- the search ----

        /** Which markers each table, the metrics and the logs hold. */
        private fun sweep(): Map<String, Set<String>> {
            val tables =
                dsl
                    .fetch(
                        "SELECT schemaname || '.' || tablename FROM pg_catalog.pg_tables " +
                            "WHERE schemaname IN ('public', 'platform_runtime')",
                    ).map { it.get(0, String::class.java) }
            val places = sortedMapOf<String, String>()
            dsl
                .fetch(
                    tables.joinToString(" UNION ALL ") {
                        "SELECT '$it', to_jsonb(t)::text FROM $it t"
                    },
                ).groupBy(
                    { it.get(0, String::class.java) },
                    { it.get(1, String::class.java) },
                ).forEach { (table, rows) -> places[table] = rows.joinToString("\n") }
            places["metrics"] =
                meters.meters.joinToString("\n") { meter ->
                    meter.id.name + meter.id.tags.joinToString { "${it.key}=${it.value}" }
                }
            places["logs"] = logs.snapshot().joinToString("\n", transform = ::rendered)
            return places
                .mapValues { (_, text) -> held(text.lowercase()) }
                .filterValues { it.isNotEmpty() }
        }

        private fun held(text: String): Set<String> =
            MARKERS
                .filter { (_, value) ->
                    val lower = value.lowercase()
                    lower in text || hex(lower) in text || hex(value) in text ||
                        hex(value.uppercase()) in text
                }.keys
                .toSortedSet()

        private fun hex(value: String): String =
            value.toByteArray().joinToString("") { "%02x".format(it) }

        private fun rendered(event: ILoggingEvent): String =
            buildString {
                append(event.formattedMessage)
                event.mdcPropertyMap.values.forEach { append(' ').append(it) }
                event.keyValuePairs.orEmpty().forEach { append(' ').append(it.value) }
                generateSequence(event.throwableProxy, IThrowableProxy::getCause).forEach {
                    append(' ').append(it.className).append(' ').append(it.message)
                }
            }

        /** One marker in a record, the logs and a metric, and one as bytes, to be found. */
        private fun plant() {
            dsl
                .insertInto(AUDIT_EVENT)
                .set(
                    AUDIT_EVENT.ORGANISATION_ID,
                    UUID(0, 0),
                ).set(
                    AUDIT_EVENT.ACTOR_TYPE,
                    "SYSTEM",
                ).set(AUDIT_EVENT.ACTION, "test.plant")
                .set(AUDIT_EVENT.EVENT_TYPE, "TEST")
                .set(AUDIT_EVENT.ENTITY_TYPE, "TEST")
                .set(AUDIT_EVENT.OUTCOME, "SUCCESS")
                .set(AUDIT_EVENT.SEVERITY, "INFO")
                .set(
                    AUDIT_EVENT.METADATA_JSONB,
                    JSONB.valueOf("""{"a":"$PLANTED","b":"${hex(PLANTED_BYTES)}"}"""),
                ).set(
                    AUDIT_EVENT.EVENT_TIME,
                    OffsetDateTime.now(),
                ).execute()
            LoggerFactory.getLogger(javaClass).info("Planted {}", PLANTED)
            meters.counter("test.plant", "value", PLANTED).increment()
        }

        private companion object {
            const val WAIT = 90L
            const val FIRST = "Qzfirstname"
            const val MIDDLE = "Qzmiddlename"
            const val LAST = "Qzlastname"
            const val NEW_LAST = "Qznewsurname"
            const val BORN = "17-03-1987"
            const val BIRTHPLACE = "Qzbirthplace"
            const val OCCUPATION = "Qzoccupation"
            const val STREET = "Qzstreet 4411"
            const val NEW_STREET = "Qzavenue 9922"
            const val LOCALITY = "Qzlocality"
            const val NATIONAL_ID = "77123456789012"
            const val MISTYPED = "66554433221100"
            const val PHONE_NUMBER = "+255712345987"
            const val NEW_PHONE_NUMBER = "+255712345654"
            const val MISTYPED_PHONE = "+255712345321"
            const val EMAIL = "qzmailbox@example.org"
            const val KIN = "Qzkinperson"
            const val KIN_PHONE = "+255712666111"
            const val NOMINEE = "Qznomineeperson"
            const val NOMINEE_PHONE = "+255712666222"
            const val NOMINEE_ID = "55667788990011"
            const val PAYROLL = "QZPAY77001"
            const val PAYMENT = "QZREF551177"
            const val IMPORTED = "Qzimported"
            const val IMPORTED_ID = "44332211009988"
            const val IMPORTED_PHONE = "+255712777333"
            const val IMPORTED_PAYROLL = "QZPAY88002"
            const val MISTYPED_NAME = "Qzwrongconfirmation"
            const val CHANGE_REASON = "Qzreasonchange"
            const val KYC_REASON = "Qzreasonkyc"
            const val SUSPEND_REASON = "Qzreasonsuspend"
            const val REJECT_REASON = "Qzreasonrefused"
            const val REFUSAL_REASON = "Qzreasonprivacy"
            const val RESOLUTION = "Qzresolution"
            const val WITHDRAWAL_REASON = "Qzreasonwithdraw"
            const val RETURN_REASON = "Qzreasonreturn"
            const val REJECTION_REASON = "Qzreasonrejection"
            const val PLANTED = "Qzplantedvalue"
            const val PLANTED_BYTES = "Qzplantedbytes"

            /** A finding's name to the value searched for. */
            val MARKERS: Map<String, String> =
                mapOf(
                    "name:first" to FIRST,
                    "name:middle" to MIDDLE,
                    "name:last" to LAST,
                    "name:new" to NEW_LAST,
                    "birth" to "1987-03-17",
                    "birth:stated" to BORN,
                    "birthplace" to BIRTHPLACE,
                    "occupation" to OCCUPATION,
                    "address:street" to STREET,
                    "address:new" to NEW_STREET,
                    "address:locality" to LOCALITY,
                    "national-id" to NATIONAL_ID,
                    "national-id:mistyped" to MISTYPED,
                    "phone" to PHONE_NUMBER.takeLast(9),
                    "phone:new" to NEW_PHONE_NUMBER.takeLast(9),
                    "phone:mistyped" to MISTYPED_PHONE.takeLast(9),
                    "email" to EMAIL,
                    "kin-name" to KIN,
                    "kin-phone" to KIN_PHONE.takeLast(9),
                    "nominee-name" to NOMINEE,
                    "nominee-phone" to NOMINEE_PHONE.takeLast(9),
                    "nominee-id" to NOMINEE_ID,
                    "payroll" to PAYROLL,
                    "payment-reference" to PAYMENT,
                    "name:imported" to IMPORTED,
                    "national-id:imported" to IMPORTED_ID,
                    "phone:imported" to IMPORTED_PHONE.takeLast(9),
                    "payroll:imported" to IMPORTED_PAYROLL,
                    "typed-confirmation" to MISTYPED_NAME,
                    "reason:change" to CHANGE_REASON,
                    "reason:kyc" to KYC_REASON,
                    "reason:suspend" to SUSPEND_REASON,
                    "reason:refused" to REJECT_REASON,
                    "reason:privacy" to REFUSAL_REASON,
                    "reason:resolution" to RESOLUTION,
                    "reason:withdraw" to WITHDRAWAL_REASON,
                    "reason:return" to RETURN_REASON,
                    "reason:rejection" to REJECTION_REASON,
                    "share:reversal" to PrivacySweepShares.SHARE_REVERSAL_REASON,
                    "share:reversal-refused" to PrivacySweepShares.SHARE_REVERSAL_REFUSAL,
                    "share:reversed" to PrivacySweepShares.SHARE_REVERSED_REASON,
                    "share:transfer" to PrivacySweepShares.SHARE_TRANSFER_REASON,
                    "share:transfer-refused" to PrivacySweepShares.SHARE_TRANSFER_REFUSAL,
                    "share:offset" to PrivacySweepShares.SHARE_OFFSET_REASON,
                    "share:offset-refused" to PrivacySweepShares.SHARE_OFFSET_REFUSAL,
                    "deposit:name" to PrivacySweepDeposits.ACCOUNT_NAME,
                    "deposit:child" to PrivacySweepDeposits.CHILD_NAME,
                    "deposit:child-born" to PrivacySweepDeposits.CHILD_BORN,
                    "deposit:request" to PrivacySweepDeposits.REQUEST_REASON,
                    "deposit:request-refused" to PrivacySweepDeposits.REQUEST_REFUSAL,
                    "deposit:order" to PrivacySweepDeposits.LEGAL_ORDER,
                    "deposit:offset" to PrivacySweepDeposits.OFFSET_REASON,
                    "deposit:offset-refused" to PrivacySweepDeposits.OFFSET_REFUSAL,
                    "planted" to PLANTED,
                    "planted-bytes" to PLANTED_BYTES,
                )

            /** Where no value may ever be: permanent, operational and exported records. */
            val NEVER =
                setOf(
                    "public.audit_event",
                    "public.configuration_change",
                    "public.member_transition_log",
                    "public.api_idempotency_record",
                    "public.notification_dispatch",
                    "platform_runtime.outbox_record",
                    "platform_runtime.jobrunr_jobs",
                    "metrics",
                    "logs",
                )

            /**
             * The member's own records, where the design keeps text. Each is in the access export
             * and overwritten by erasure (the rejected applicant's reason is gone already, and a
             * KYC review's send-back reason is cleared when it is submitted again). Dates of birth,
             * identity and tax numbers, phones, email, payroll numbers and relatives' contacts and
             * numbers appear in none: they are encrypted.
             */
            val PLAINTEXT_BY_DESIGN: Map<String, List<String>> =
                mapOf(
                    "public.data_subject_request" to listOf("reason:privacy"),
                    "public.deposit_account" to listOf("deposit:name"),
                    "public.deposit_account_request" to
                        listOf("deposit:order", "deposit:request", "deposit:request-refused"),
                    "public.deposit_hold" to listOf("deposit:order"),
                    "public.deposit_offset" to
                        listOf("deposit:offset", "deposit:offset-refused"),
                    "public.member" to
                        listOf(
                            "name:first",
                            "name:imported",
                            "name:last",
                            "name:middle",
                            "reason:return",
                            "reason:withdraw",
                        ),
                    "public.member_address" to
                        listOf("address:locality", "address:new", "address:street"),
                    "public.member_document" to listOf("payment-reference"),
                    "public.member_exit" to listOf("reason:resolution", "reason:withdraw"),
                    "public.member_person" to
                        listOf(
                            "birthplace",
                            "name:first",
                            "name:imported",
                            "name:last",
                            "name:middle",
                            "occupation",
                        ),
                    "public.member_related_party" to listOf("kin-name", "nominee-name"),
                    "public.member_revision" to listOf("reason:change"),
                    "public.member_status_request" to listOf("reason:refused", "reason:suspend"),
                    "public.member_transition_reason" to
                        listOf("reason:return", "reason:suspend", "reason:withdraw"),
                    "public.share_movement" to listOf("share:reversed"),
                    "public.share_offset" to listOf("share:offset", "share:offset-refused"),
                    "public.share_reversal" to
                        listOf("share:reversal", "share:reversal-refused", "share:reversed"),
                    "public.share_transfer" to
                        listOf("share:transfer", "share:transfer-refused"),
                )
        }
    }

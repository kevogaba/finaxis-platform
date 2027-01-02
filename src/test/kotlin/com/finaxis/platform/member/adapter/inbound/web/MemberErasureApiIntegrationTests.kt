package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.messaging.RecipientDirectory
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.common.messaging.RecipientQuery
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.DATA_SUBJECT_REQUEST
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_ADDRESS
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.MEMBER_PERSON
import com.finaxis.platform.jooq.tables.references.MEMBER_RELATED_PARTY
import com.finaxis.platform.jooq.tables.references.MEMBER_SIGNATORY
import com.finaxis.platform.jooq.tables.references.MEMBER_TRANSITION_REASON
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.ConsentPurpose
import com.finaxis.platform.member.MemberConsents
import com.finaxis.platform.member.application.privacy.DataSubjectRequestService
import com.finaxis.platform.member.application.privacy.MemberErasureService
import com.finaxis.platform.member.application.privacy.RefuseDataSubjectRequestCommand
import com.finaxis.platform.member.application.query.MemberActor
import org.awaitility.Awaitility.await
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.time.Duration
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Full-stack proof of erasure (#542, ADR 0062 D14, P15): a second person approves it, it leaves no
 * personal data, and who may be erased when.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberErasureApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberPrivacyApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @Autowired private lateinit var consents: MemberConsents

        @Autowired private lateinit var recipients: RecipientDirectory

        @Autowired private lateinit var erasures: MemberErasureService

        @Autowired private lateinit var requestService: DataSubjectRequestService

        @Test
        fun `erasure needs a second person and leaves no personal data`() {
            val tenant = registry()
            val branch = branch(tenant.id)
            val id = captureId(tenant.maker, Form(branch).capture())
            val employer = personalData(tenant, id)
            val officer = officer(tenant.id)
            val approver = officer(tenant.id)
            val today = today(tenant.id)
            val request =
                open(officer, id, "ERASURE", today, today.plusDays(10)).expect(201).text("id")
            val access =
                open(officer, id, "ACCESS", today, today.plusDays(10)).expect(201).text("id")

            assertEquals(
                "data_subject_request.wrong_kind",
                post(officer, "$request/complete", """{"outcome_code":"FULFILLED"}""")
                    .expect(409)
                    .text("code"),
            )
            val subject =
                get(approver, "${ApiPaths.DATA_SUBJECT_REQUESTS}/$request")
                    .expect(200)
                    .required("subject")
            assertEquals(NAME, subject.text("display_name"))
            assertEquals("DRAFT", subject.text("status"))
            assertEquals(
                "data_subject_request.approver_is_requester",
                approve(officer, request).expect(403).text("code"),
            )
            assertEquals(
                "member.erasure_confirmation_mismatch",
                approve(approver, request, "Somebody Else").expect(422).text("code"),
            )
            assertNull(member(id).erasedAt)
            approve(approver, request).expect(200)

            assertErased(tenant, id, employer)
            assertRequestsAndSigningClosed(officer, tenant.id, access, id)
            assertNothingMoreIsTaken(officer, tenant, id, employer)
        }

        @Test
        fun `an erasure and a refusal of the same member's request take turns`() {
            val tenant = registry()
            val officer = officer(tenant.id)
            val approver = officer(tenant.id)
            val today = today(tenant.id)

            listOf(true, false).forEach { erasureFirst ->
                val id = captureId(tenant.maker, Form(branch(tenant.id)).capture())

                fun request(kind: String) =
                    UUID.fromString(
                        open(officer, id, kind, today, today.plusDays(10)).expect(201).text("id"),
                    )
                val erasure = request("ERASURE")
                val other = request("OBJECTION")
                val erase: () -> Unit = {
                    erasures.approve(MemberActor(approver.userId(), tenant.id), erasure, NAME)
                }
                val refuse: () -> Unit = {
                    requestService.refuse(
                        RefuseDataSubjectRequestCommand(
                            MemberActor(officer.userId(), tenant.id),
                            other,
                            "Personal words",
                        ),
                    )
                }

                val second =
                    race(tenant.id, if (erasureFirst) erase else refuse) {
                        if (erasureFirst) refuse() else erase()
                    }

                assertNotNull(member(id).erasedAt)
                val row =
                    dsl
                        .selectFrom(DATA_SUBJECT_REQUEST)
                        .where(DATA_SUBJECT_REQUEST.ID.eq(other))
                        .fetchSingle()
                if (erasureFirst) {
                    assertTrue(second is ConflictException)
                    assertEquals("COMPLETED", row.status)
                } else {
                    assertNull(second)
                    assertEquals("REFUSED", row.status)
                    assertEquals("[erased]", row.refusalReason)
                }
            }
        }

        /** A table that refers to a member either loses its personal data or holds none. */
        @Test
        fun `every table that refers to a member is accounted for by erasure`() {
            val referring =
                dsl
                    .fetch(
                        """
                        SELECT DISTINCT c.relname
                        FROM pg_catalog.pg_constraint k
                        JOIN pg_catalog.pg_class c ON c.oid = k.conrelid
                        WHERE k.contype = 'f' AND k.confrelid = 'public.member'::regclass
                        """.trimIndent(),
                    ).map { it.get(0, String::class.java) }
                    .toSet()
            val erased =
                setOf(
                    "member_person",
                    "member_address",
                    "member_identifier",
                    "member_related_party",
                    "member_employment",
                    "member_signatory",
                    "member_document",
                    "member_revision",
                    "data_subject_request",
                    "kyc_review",
                    "member_transition_reason",
                    "member_status_request",
                    "member_exit",
                    "member_exit_dropped_cancellation",
                    "member_acknowledgement",
                    "share_transfer",
                    "member_payout_account",
                    "payout_instruction",
                    "receipt",
                    "suspense_resolution",
                    "teller_approval",
                    "checkoff_remittance_line",
                    "deposit_account",
                    "loan_insider",
                    "loan_application",
                )
            // What a person typed about shares is on the account's movements and reversals.
            val nothingPersonal =
                setOf(
                    "member_consent",
                    "member_transition_log",
                    "share_account",
                    "deposit_opening_line",
                    "checkoff_schedule_line",
                    "suspense_item",
                    "loan_account",
                    "loan_opening_line",
                    "guarantee",
                )

            assertEquals(erased + nothingPersonal, referring)
        }

        @Test
        fun `a current member is refused, and a former one waits out the retention period`() {
            val tenant = tenant()
            val branch = branch(tenant.id)
            val active = captureId(tenant.maker, Form(branch).capture())
            val former = captureId(tenant.maker, Form(branch).capture())
            val rejected = captureId(tenant.maker, Form(branch).capture())
            val today = today(tenant.id)
            admitted(active, "1", "ACTIVE", null)
            admitted(former, "2", "EXITED", today.minusYears(8))
            reject(tenant.id, rejected, today.minusYears(2))
            val officer = officer(tenant.id)
            val approver = officer(tenant.id)

            fun erasure(member: UUID) =
                open(officer, member, "ERASURE", today, today.plusDays(10)).expect(201).text("id")

            fun refusal(request: String) =
                approve(approver, request, confirmationFor(request)).expect(409).text("code")

            fun expired() =
                get(officer, "${ApiPaths.DATA_SUBJECT_REQUESTS}/expired-records")
                    .expect(200)
                    .required("items")
                    .values()
                    .onEach { assertTrue(it.text("display_name").isNotBlank()) }
                    .map { it.text("member_id") }
                    .toSet()

            assertEquals("member.erasure_current_member", refusal(erasure(active)))
            val pending = erasure(former)
            assertEquals("member.erasure_retention_not_configured", refusal(pending))
            assertEquals(setOf("$rejected"), expired())

            retain(tenant, "10")
            assertEquals("member.erasure_retention_not_elapsed", refusal(pending))
            retain(tenant, "7")
            assertEquals(setOf("$rejected", "$former"), expired())
            approve(approver, pending, "2").expect(200)
            approve(approver, erasure(rejected)).expect(200)
            // The history keeps its entries and loses their words.
            assertEquals(
                listOf<String?>(null),
                dsl
                    .selectFrom(MEMBER_TRANSITION_REASON)
                    .where(MEMBER_TRANSITION_REASON.MEMBER_ID.eq(rejected))
                    .fetch { it.reason },
            )
            assertEquals(emptySet(), expired())
            assertNull(member(active).erasedAt)
        }

        /** An identifier, a next of kin, a job, a group to sign for and a consent. */
        private fun personalData(
            tenant: Registry,
            id: UUID,
        ): UUID {
            identify(tenant.maker, id).expect(200)
            relate(tenant.maker, id)
            val group = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            val employer = approved(tenant, "E-1", "Mlima", "CO-1")
            val job = employments(2, employment(employer, "PAY 77", "01-01-2020"))
            replace(tenant.maker, id, job).expect(200)
            signs(tenant.id, group, id)
            consent(officer(tenant.id), id, "MARKETING", true).expect(201)
            return employer
        }

        private fun assertErased(
            tenant: Registry,
            id: UUID,
            employer: UUID,
        ) {
            assertNotNull(member(id).erasedAt)
            assertErasedShownOnlyWhenAsked(tenant, id)
            assertNothingPersonalIn(id)
            assertIdentifiersAndJobsCleared(tenant, id, employer)
            assertFalse(consents.allows(tenant.id, id, ConsentPurpose.MARKETING, null))
            assertNull(
                recipients.resolve(
                    RecipientQuery(
                        tenant.id,
                        RecipientKind.MEMBER,
                        id,
                        "member.application.approved",
                    ),
                ),
            )
            assertEquals(3, audits(tenant.id, "member.erase"))
            assertFalse(
                "Somebody Else" in
                    dsl
                        .selectFrom(AUDIT_EVENT)
                        .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.id))
                        .fetch()
                        .formatJSON(),
            )
        }

        private fun assertErasedShownOnlyWhenAsked(
            tenant: Registry,
            id: UUID,
        ) {
            assertNotNull(
                get(tenant.maker, "${ApiPaths.MEMBERS}/$id").expect(200).nullable("erased_at"),
            )

            fun listed(query: String) =
                get(tenant.maker, "${ApiPaths.MEMBERS}$query")
                    .expect(200)
                    .required("items")
                    .toList()
                    .filter { it.text("id") == "$id" }
            assertEquals(emptyList(), listed(""))
            assertNotNull(listed("?include_erased=true").single().nullable("erased_at"))
        }

        private fun assertRequestsAndSigningClosed(
            officer: AppPrincipalAuthenticationToken,
            organisation: UUID,
            access: String,
            id: UUID,
        ) {
            // The member's other open requests are closed with it.
            val other = get(officer, "${ApiPaths.DATA_SUBJECT_REQUESTS}/$access").expect(200)
            assertEquals("NO_ACTION_NEEDED", other.text("outcome_code"))
            val signatory =
                dsl
                    .selectFrom(MEMBER_SIGNATORY)
                    .where(MEMBER_SIGNATORY.SIGNATORY_MEMBER_ID.eq(id))
                    .fetchSingle()
            assertEquals("[erased]", signatory.role)
            assertNotNull(signatory.endedAt)
            val logged =
                dsl
                    .selectFrom(CONFIGURATION_CHANGE)
                    .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(organisation))
                    .and(CONFIGURATION_CHANGE.TABLE_AFFECTED.eq("member_signatory"))
                    .fetch()
            assertEquals(2, logged.size)
        }

        private fun assertNothingMoreIsTaken(
            officer: AppPrincipalAuthenticationToken,
            tenant: Registry,
            id: UUID,
            employer: UUID,
        ) {
            val read = get(officer, "${ApiPaths.MEMBERS}/$id").expect(200)
            assertEquals("[erased]", read.text("display_name"))
            assertEquals(
                "member.erased",
                consent(officer, id, "MARKETING", true).expect(409).text("code"),
            )
            assertEquals(
                "member.erased",
                identify(tenant.maker, id, 9).expect(409).text("code"),
            )
            // Another draft may now take the payroll number.
            val colleague = captureId(tenant.maker, Form(branch(tenant.id)).capture())
            val reused = employments(0, employment(employer, "PAY77", "01-01-2020"))
            replace(tenant.maker, colleague, reused).expect(200)
            // A request left open for an erased member keeps no text when it is refused.
            val stray = strayRequest(tenant.id, id, today(tenant.id))
            post(officer, "$stray/refuse", """{"reason":"Personal words"}""").expect(200)
            assertEquals(
                "[erased]",
                get(officer, "${ApiPaths.DATA_SUBJECT_REQUESTS}/$stray")
                    .expect(200)
                    .text("refusal_reason"),
            )
        }

        private fun assertNothingPersonalIn(id: UUID) {
            val held =
                listOf(
                    MEMBER to MEMBER.ID,
                    MEMBER_PERSON to MEMBER_PERSON.MEMBER_ID,
                    MEMBER_ADDRESS to MEMBER_ADDRESS.MEMBER_ID,
                    MEMBER_RELATED_PARTY to MEMBER_RELATED_PARTY.MEMBER_ID,
                ).joinToString { (table, member) ->
                    dsl
                        .selectFrom(table)
                        .where(member.eq(id))
                        .fetch()
                        .formatJSON()
                }
            listOf("Zawadi", "Mollel", "Ubetu", "Farmer", "Kibo", "Neema Kin").forEach {
                assertFalse(it in held, "$it survived")
            }
        }

        private fun strayRequest(
            organisation: UUID,
            member: UUID,
            today: LocalDate,
        ): UUID {
            val id = uuidV7()
            dsl
                .insertInto(DATA_SUBJECT_REQUEST)
                .set(DATA_SUBJECT_REQUEST.ID, id)
                .set(DATA_SUBJECT_REQUEST.ORGANISATION_ID, organisation)
                .set(DATA_SUBJECT_REQUEST.MEMBER_ID, member)
                .set(DATA_SUBJECT_REQUEST.KIND, "OBJECTION")
                .set(DATA_SUBJECT_REQUEST.RECEIVED_ON, today)
                .set(DATA_SUBJECT_REQUEST.DUE_ON, today.plusDays(5))
                .set(DATA_SUBJECT_REQUEST.STATUS, "OPEN")
                .set(DATA_SUBJECT_REQUEST.CREATED_AT, OffsetDateTime.now())
                .set(DATA_SUBJECT_REQUEST.CREATED_BY, uuidV7())
                .set(DATA_SUBJECT_REQUEST.UPDATED_AT, OffsetDateTime.now())
                .execute()
            return id
        }

        /**
         * Runs [first] in a held transaction, then [second], which must wait for it; returns what
         * [second] threw.
         */
        private fun race(
            organisation: UUID,
            first: () -> Unit,
            second: () -> Unit,
        ): Throwable? {
            val held = CountDownLatch(1)
            val release = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                fun scoped(work: () -> Unit) =
                    withRequestContext { TenantDataScope.within(organisation) { work() } }
                val one =
                    pool.submit {
                        scoped {
                            transactions.executeWithoutResult {
                                first()
                                held.countDown()
                                assertTrue(release.await(WAIT, TimeUnit.SECONDS))
                            }
                        }
                    }
                assertTrue(held.await(WAIT, TimeUnit.SECONDS))
                val two =
                    pool.submit<Throwable?> {
                        runCatching {
                            scoped(
                                second,
                            )
                        }.exceptionOrNull()
                    }
                await().atMost(Duration.ofSeconds(WAIT)).until {
                    dsl
                        .fetchSingle("SELECT count(*) FROM pg_catalog.pg_locks WHERE NOT granted")
                        .get(0, Int::class.java) > 0
                }
                release.countDown()
                one.get(WAIT, TimeUnit.SECONDS)
                return two.get(WAIT, TimeUnit.SECONDS)
            } finally {
                release.countDown()
                pool.shutdownNow()
            }
        }

        private fun assertIdentifiersAndJobsCleared(
            tenant: Registry,
            id: UUID,
            employer: UUID,
        ) {
            val identifier =
                dsl
                    .selectFrom(MEMBER_IDENTIFIER)
                    .where(MEMBER_IDENTIFIER.MEMBER_ID.eq(id))
                    .fetchSingle()
            assertNotNull(identifier.supersededAt)
            assertEquals(false, identifier.isLive)
            val job = rows(id).single()
            assertNull(job.payrollNumberEnc)
            assertNull(job.payrollBlindIndex)
            assertNotNull(job.endedAt)
            assertEquals(employer, job.employerId)
            val party =
                dsl
                    .selectFrom(MEMBER_RELATED_PARTY)
                    .where(MEMBER_RELATED_PARTY.MEMBER_ID.eq(id))
                    .fetchSingle()
            assertNull(party.contactEnc)
            assertNotNull(party.endedAt)
            val found =
                send(
                    tenant.maker,
                    "${ApiPaths.MEMBERS}/search",
                    """{"identifier":{"identifier_type":"PHONE","value":"$PHONE"}}""",
                ).expect(200)
            assertFalse("$id" in found.toString())
        }
    }

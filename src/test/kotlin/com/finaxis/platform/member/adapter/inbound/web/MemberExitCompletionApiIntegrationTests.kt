package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.messaging.RecipientDirectory
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.common.messaging.RecipientQuery
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.EMPLOYER
import com.finaxis.platform.jooq.tables.references.KYC_REVIEW
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_ACKNOWLEDGEMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_EMPLOYMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_EXIT
import com.finaxis.platform.jooq.tables.references.MEMBER_RELATED_PARTY
import com.finaxis.platform.jooq.tables.references.MEMBER_STATUS_REQUEST
import com.finaxis.platform.jooq.tables.references.NOTIFICATION_DISPATCH
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.AcknowledgementPurpose
import com.finaxis.platform.member.MemberAcknowledgements
import com.finaxis.platform.member.MemberExitClearance
import com.finaxis.platform.member.MemberExitFacts
import com.finaxis.platform.member.RequestAcknowledgement
import com.finaxis.platform.member.application.checkoff.CheckOffPayroll
import com.finaxis.platform.member.application.checkoff.CheckOffPayrollQuery
import com.finaxis.platform.member.application.checkoff.CheckOffStanding
import com.finaxis.platform.member.domain.MemberEvents
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.core.io.ClassPathResource
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Full-stack proof of exit clearance and completion (#547, ADR 0062 D11 and W5). */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    MemberExitCompletionApiIntegrationTests.Products::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class MemberExitCompletionApiIntegrationTests
    @Autowired
    constructor(
        private val mvc: MockMvc,
        dsl: DSLContext,
        apiJsonCodec: ApiJsonCodec,
        organisationProvisioningService: OrganisationProvisioningService,
    ) : MemberExitApiTestSupport(mvc, dsl, apiJsonCodec, organisationProvisioningService) {
        @Autowired private lateinit var products: List<FakeProduct>

        @Autowired private lateinit var acknowledgements: MemberAcknowledgements

        @Autowired private lateinit var recipients: RecipientDirectory

        @Autowired private lateinit var payroll: CheckOffPayroll

        @Test
        fun `a voluntary exit completes after the notice, once every product has cleared`() {
            val society = society(refreshMonths = 12)
            val member = admitted(society)
            val officer = leaver(society)
            val checker = society.holder(MemberPermissions.EXIT_APPROVE)
            val request = pendingAcknowledgement(society, member)
            val exit = ask(officer, member, "VOLUNTARY").expect(201).text("id")

            dateOnly(society.tenant.id, TODAY.plusDays(NOTICE - 1))
            assertCode("member.exit_notice_not_ended", complete(checker, member, exit), 409)
            dateOnly(society.tenant.id, TODAY.plusDays(NOTICE))
            product("loans").blocks(member, "loans.outstanding")
            product("savings").blocks(member, "savings.held")
            val blocked = complete(checker, member, exit).expect(409)
            assertEquals("member.exit_not_cleared", blocked.text("code"))
            assertTrue("loans: loans.outstanding" in blocked.text("detail"))
            assertTrue("savings: savings.held" in blocked.text("detail"))
            val waiting = list(society.officer, member).single()
            assertEquals(false, waiting.required("ready_to_complete").asBoolean())
            // The two here and those of the credit risk, deposits, lending, shares and payments
            // ones.
            assertEquals(7, waiting.required("clearance").size())
            assertCode("member.exit_checker_is_requester", complete(officer, member, exit), 403)
            assertEquals(1, denials(society, "member.exit_complete"))

            product("loans").blocks(member)
            product("savings").blocks(member)
            val done = complete(checker, member, exit).expect(200)

            assertEquals("COMPLETED", done.text("status"))
            assertEquals("EXITED", status(member))
            assertEquals(TODAY.plusDays(NOTICE), exitedOn(member))
            assertEquals(0, liveIdentifiers(member))
            assertEquals(listOf("loans", "savings"), products.flatMap { it.settled(member) })
            assertEquals(1, successes(society.tenant.id, "member.exit_complete"))
            // One message by SMS and one by email.
            assertTrue(dispatches(member, MemberEvents.EXITED) > 0)
            assertEquals("CANCELLED", acknowledgementStatus(request))
            assertEquals(
                listOf("CANCELLED"),
                dsl
                    .select(KYC_REVIEW.STATUS)
                    .from(KYC_REVIEW)
                    .where(KYC_REVIEW.MEMBER_ID.eq(member))
                    .fetch(KYC_REVIEW.STATUS),
            )
            val held = list(society.officer, member).single()
            assertEquals(7, held.required("clearance").size())
            assertCode("member.exit_not_pending", complete(checker, member, exit), 409)
        }

        @Test
        fun `whoever left is still named to the employer they had, never to an earlier one`() {
            val society = society(refreshMonths = 12)
            val member = admitted(society)
            val employer = employment(society, member, "NOW")
            val former = employment(society, member, "FORMER", ended = OffsetDateTime.now())
            val exit = ask(leaver(society), member, "VOLUNTARY").expect(201).text("id")
            dateOnly(society.tenant.id, TODAY.plusDays(NOTICE))
            val checker = society.holder(MemberPermissions.EXIT_APPROVE)
            complete(checker, member, exit).expect(200)

            fun staff(
                of: UUID,
                leftSince: LocalDate,
            ) = payroll
                .employees(
                    CheckOffPayrollQuery(
                        society.tenant.id,
                        of,
                        on = TODAY.plusDays(NOTICE),
                        leftSince,
                    ),
                    after = null,
                    limit = 10,
                ).map { it.memberId to it.standing }

            assertEquals(
                listOf(member to CheckOffStanding.NOT_ACTIVE),
                staff(employer, TODAY.plusDays(NOTICE)),
            )
            assertEquals(emptyList(), staff(employer, TODAY.plusDays(NOTICE + 1)))
            assertEquals(emptyList(), staff(former, TODAY))
        }

        private fun employment(
            society: Society,
            member: UUID,
            code: String,
            ended: OffsetDateTime? = null,
        ): UUID {
            val now = OffsetDateTime.now()
            val employer =
                dsl
                    .insertInto(EMPLOYER)
                    .set(EMPLOYER.ORGANISATION_ID, society.tenant.id)
                    .set(EMPLOYER.CODE, code)
                    .set(EMPLOYER.NAME, "Employer $code")
                    .set(EMPLOYER.STATUS, "ACTIVE")
                    .set(EMPLOYER.PROPOSED_BY, uuidV7())
                    .set(EMPLOYER.DECIDED_BY, uuidV7())
                    .set(EMPLOYER.DECIDED_AT, now)
                    .set(EMPLOYER.CREATED_AT, now)
                    .set(EMPLOYER.UPDATED_AT, now)
                    .returning(EMPLOYER.ID)
                    .fetchSingle()
                    .id!!
            dsl
                .insertInto(MEMBER_EMPLOYMENT)
                .set(MEMBER_EMPLOYMENT.ORGANISATION_ID, society.tenant.id)
                .set(MEMBER_EMPLOYMENT.MEMBER_ID, member)
                .set(MEMBER_EMPLOYMENT.EMPLOYER_ID, employer)
                .set(MEMBER_EMPLOYMENT.FROM_DATE, LocalDate.of(2020, 1, 1))
                .set(MEMBER_EMPLOYMENT.ENDED_AT, ended)
                .set(MEMBER_EMPLOYMENT.CREATED_AT, now)
                .set(MEMBER_EMPLOYMENT.UPDATED_AT, now)
                .execute()
            return employer
        }

        @Test
        fun `a product that fails to settle keeps the member in`() {
            val society = society()
            val member = admitted(society)
            val exit = ask(leaver(society), member, "VOLUNTARY").expect(201).text("id")
            dateOnly(society.tenant.id, TODAY.plusDays(NOTICE))
            product("savings").failsToSettle(member)

            val checker = society.holder(MemberPermissions.EXIT_APPROVE)
            assertCode("savings.settlement_refused", complete(checker, member, exit), 409)

            assertEquals("EXITING", status(member))
            assertEquals(0, successes(society.tenant.id, "member.exit_complete"))
            assertTrue(liveIdentifiers(member) > 0)
        }

        @Test
        fun `a pending cancellation or change holds the completion back`() {
            val society = society()
            val member = admitted(society)
            val officer = leaver(society)
            val exit = ask(officer, member, "VOLUNTARY").expect(201).text("id")
            val checker = society.holder(MemberPermissions.EXIT_APPROVE)
            mvc
                .post("${ApiPaths.MEMBERS}/$member/changes") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"row_version":${version(member)},"documents":true}"""
                    with(authentication(society.maker))
                }.expect(201)
            dateOnly(society.tenant.id, TODAY.plusDays(NOTICE))

            assertCode("member.change_pending", complete(checker, member, exit), 409)
            step(officer, member, exit, "withdraw", "Stays").expect(200)
            assertCode("member.exit_withdrawal_pending", complete(checker, member, exit), 409)
        }

        @Test
        fun `a waiting status change holds the completion back`() {
            val society = society()
            val member = admitted(society)
            val exit = ask(leaver(society), member, "VOLUNTARY").expect(201).text("id")
            // No route proposes one for a leaver, so it is planted.
            dsl
                .insertInto(MEMBER_STATUS_REQUEST)
                .set(MEMBER_STATUS_REQUEST.ORGANISATION_ID, society.tenant.id)
                .set(MEMBER_STATUS_REQUEST.MEMBER_ID, member)
                .set(MEMBER_STATUS_REQUEST.KIND, "SUSPEND")
                .set(MEMBER_STATUS_REQUEST.REASON, "Arrears")
                .set(MEMBER_STATUS_REQUEST.STATUS, "PENDING")
                .set(MEMBER_STATUS_REQUEST.REQUESTED_BY, society.maker.principal.userId)
                .set(MEMBER_STATUS_REQUEST.CREATED_AT, OffsetDateTime.now())
                .set(MEMBER_STATUS_REQUEST.UPDATED_AT, OffsetDateTime.now())
                .execute()
            dateOnly(society.tenant.id, TODAY.plusDays(NOTICE))

            val checker = society.holder(MemberPermissions.EXIT_APPROVE)
            assertCode("member.status_request_pending", complete(checker, member, exit), 409)

            assertEquals("EXITING", status(member))
        }

        @Test
        fun `with the switch off the recorder completes, and it is recorded so`() {
            val society = society()
            val member = admitted(society)
            val officer = leaver(society)
            setting(
                society.tenant.id,
                "require_maker_checker_for_member_exit_completion",
                "false",
            )
            val exit = ask(officer, member, "EXPELLED").expect(201).text("id")
            assertCode("member.exit_evidence_missing", complete(officer, member, exit), 409)
            resolve(officer, member, exit)

            complete(officer, member, exit).expect(200)

            assertEquals("EXITED", status(member))
            val audit =
                dsl
                    .selectFrom(AUDIT_EVENT)
                    .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.tenant.id))
                    .and(AUDIT_EVENT.ACTION.eq("member.exit_complete"))
                    .fetchSingle()
            assertEquals("HIGH", audit.severity)
            assertTrue("selfApproved" in checkNotNull(audit.metadataJsonb).data())
        }

        @Test
        fun `whoever stated a resolution before V97 is still not the checker`() {
            val society = society()
            val member = admitted(society)
            val officer = leaver(society)
            val stated = leaver(society)
            val exit = ask(officer, member, "EXPELLED").expect(201).text("id")
            resolve(stated, member, exit)
            // As the row stood before the column existed.
            dsl
                .update(MEMBER_EXIT)
                .setNull(MEMBER_EXIT.RESOLUTION_RECORDED_BY)
                .where(MEMBER_EXIT.ID.eq(UUID.fromString(exit)))
                .execute()

            backfillResolutionAuthors()

            assertCode("member.exit_checker_is_requester", complete(stated, member, exit), 403)
            complete(society.holder(MemberPermissions.EXIT_APPROVE), member, exit).expect(200)
        }

        /** `V97`'s backfill, run again as the owner. */
        private fun backfillResolutionAuthors() {
            val file =
                ClassPathResource("db/migration/V97__member_exit_completion.sql")
                    .inputStream
                    .use { it.readAllBytes().decodeToString() }
            val start = file.indexOf("UPDATE public.member_exit e")
            assertTrue(start > 0, "the backfill is in V97")
            database.ownerDsl.execute(file.substring(start, file.indexOf(";", start)))
        }

        @Test
        fun `a death is told to the nominees and to nobody else`() {
            val society = society()
            val member = admittedWithNominee(society)
            val officer = leaver(society)
            val exit = ask(officer, member, "DECEASED").expect(201).text("id")
            upload(officer, member, exit, "DEATH_RECORD").expect(201)
            // Whoever filed the evidence does not complete.
            assertCode("member.exit_checker_is_requester", complete(officer, member, exit), 403)

            complete(society.holder(MemberPermissions.EXIT_APPROVE), member, exit).expect(200)

            assertEquals(0, dispatches(member, MemberEvents.EXIT_REQUESTED))
            assertEquals(0, dispatches(member, MemberEvents.EXITED))
            val nominee =
                checkNotNull(
                    dsl.fetchValue(
                        MEMBER_RELATED_PARTY.ID,
                        MEMBER_RELATED_PARTY.MEMBER_ID
                            .eq(member)
                            .and(MEMBER_RELATED_PARTY.RELATION_KIND.eq("NOMINEE")),
                    ),
                )
            assertTrue(dispatches(nominee, MemberEvents.DECEASED_NOMINEE) > 0)
            val told =
                checkNotNull(
                    resolved(society, RecipientKind.RELATED_PARTY, nominee, "nominee"),
                )
            assertEquals("Baraka Nominee", told.displayName)
            assertEquals("+255712000333", told.phoneNumber)
            assertEquals(displayName(member), told.values["member_name"])
            assertNull(resolved(society, RecipientKind.MEMBER, member, "member"))
            val view = list(society.officer, member).single()
            assertEquals(0, view.required("nominees_to_call").size())
        }

        @Test
        fun `a nominee no message reaches is listed for staff to call`() {
            val society = society()
            val member = admittedWithNominee(society, "c/o the village chairman")
            val officer = leaver(society)
            val exit = ask(officer, member, "DECEASED").expect(201).text("id")
            upload(officer, member, exit, "DEATH_RECORD").expect(201)
            assertEquals(0, list(officer, member).single().required("nominees_to_call").size())
            val checker = society.holder(MemberPermissions.EXIT_APPROVE)
            complete(checker, member, exit).expect(200)

            val toCall = list(checker, member).single().required("nominees_to_call").single()
            assertEquals("Baraka Nominee", toCall.text("full_name"))
            assertEquals("c/o the village chairman", toCall.text("contact"))
            // Only a holder of the exit approval is shown the contact.
            val reader = list(society.officer, member).single().required("nominees_to_call")
            assertEquals("Baraka Nominee", reader.single().text("full_name"))
            assertTrue(reader.single().required("contact").isNull)
        }

        private fun leaver(society: Society): AppPrincipalAuthenticationToken =
            society.holder(MemberPermissions.STATUS_CHANGE, MemberPermissions.EXIT_APPROVE)

        private fun product(code: String): FakeProduct = products.single { it.product == code }

        private fun complete(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            exit: String,
        ): ResultActionsDsl = step(token, member, exit, "complete")

        private fun resolve(
            token: AppPrincipalAuthenticationToken,
            member: UUID,
            exit: String,
        ) {
            mvc
                .post("${ApiPaths.MEMBERS}/$member/exits/$exit/resolution") {
                    header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content =
                        """{"resolution_reference":"AGM-7","row_version":${exitVersion(exit)}}"""
                    with(authentication(token))
                }.expect(200)
        }

        private fun admittedWithNominee(
            society: Society,
            contact: String = "+255712000333",
        ): UUID {
            val member = draft(society)
            details(society, member)
            identifiers(
                society,
                member,
                "NATIONAL_ID" to "19900131AB",
                "PHONE" to society.rules.phone,
                "TAX_ID" to "A19900131AB",
            )
            amend(
                society.maker,
                "$member/related-parties",
                """{"row_version":${version(member)},"related_parties":[
                    {"relation_kind":"NEXT_OF_KIN","full_name":"Neema Kin",
                    "relationship":"Sister"},
                    {"relation_kind":"NOMINEE","full_name":"Baraka Nominee",
                    "relationship":"Son","contact":"$contact",
                    "allocation_percent":"100.00","date_of_birth":"01-01-1990"}]}""",
            ).expect(200)
            society.rules.documents.forEach { document(society, member, it) }
            consentToProcessing(society, member)
            submit(society, member).expect(200)
            verifyAll(society, member)
            act(society.verifier, member, "complete-verification").expect(200)
            act(society.approver, member, "approve").expect(200)
            act(society.approver, member, "admit").expect(200)
            return member
        }

        private fun pendingAcknowledgement(
            society: Society,
            member: UUID,
        ): UUID =
            withRequestContext {
                TenantDataScope.within(society.tenant.id) {
                    transactions.execute {
                        acknowledgements
                            .request(
                                RequestAcknowledgement(
                                    society.tenant.id,
                                    member,
                                    AcknowledgementPurpose.GUARANTEE,
                                    uuidV7(),
                                    Instant.now().plus(Duration.ofDays(2)),
                                    society.maker.principal.userId,
                                ),
                            ).id
                    }
                }
            }

        private fun acknowledgementStatus(id: UUID): String? =
            dsl.fetchValue(MEMBER_ACKNOWLEDGEMENT.STATUS, MEMBER_ACKNOWLEDGEMENT.ID.eq(id))

        private fun resolved(
            society: Society,
            kind: RecipientKind,
            id: UUID,
            who: String,
        ) = withRequestContext {
            val event =
                if (who == "nominee") MemberEvents.DECEASED_NOMINEE else MemberEvents.EXITED
            recipients.resolve(RecipientQuery(society.tenant.id, kind, id, event))
        }

        private fun exitedOn(member: UUID) = dsl.fetchValue(MEMBER.EXITED_ON, MEMBER.ID.eq(member))

        private fun displayName(member: UUID): String {
            val name = dsl.fetchValue(MEMBER.DISPLAY_NAME, MEMBER.ID.eq(member))
            assertNotNull(name)
            return name
        }

        private fun dispatches(
            recipient: UUID,
            event: String,
        ): Int =
            dsl.fetchCount(
                NOTIFICATION_DISPATCH,
                NOTIFICATION_DISPATCH.RECIPIENT_ID
                    .eq(recipient)
                    .and(NOTIFICATION_DISPATCH.EVENT_CODE.eq(event)),
            )

        private fun successes(
            organisation: UUID,
            action: String,
        ): Int =
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(organisation)
                    .and(AUDIT_EVENT.ACTION.eq(action))
                    .and(AUDIT_EVENT.OUTCOME.eq("SUCCESS")),
            )

        /** Two products that answer what a test tells them to, per member. */
        class FakeProduct(
            override val product: String,
        ) : MemberExitClearance {
            private val reasons = ConcurrentHashMap<UUID, Set<String>>()
            private val failing = ConcurrentHashMap.newKeySet<UUID>()
            private val settlements = ConcurrentHashMap.newKeySet<UUID>()

            override fun blockers(exit: MemberExitFacts): Set<String> =
                reasons[exit.memberId].orEmpty()

            override fun settle(
                exit: MemberExitFacts,
                actorId: UUID,
            ) {
                if (exit.memberId in failing) {
                    throw ConflictException(
                        code = "$product.settlement_refused",
                        safeDetail = "The settlement was refused.",
                    )
                }
                settlements += exit.memberId
            }

            fun blocks(
                member: UUID,
                vararg codes: String,
            ) {
                reasons[member] = codes.toSet()
            }

            fun failsToSettle(member: UUID) {
                failing += member
            }

            fun settled(member: UUID): List<String> =
                if (member in settlements) listOf(product) else emptyList()
        }

        @TestConfiguration(proxyBeanMethods = false)
        class Products {
            @Bean
            fun loansClearance() = FakeProduct("loans")

            @Bean
            fun savingsClearance() = FakeProduct("savings")

            /** For [MemberDormancyIntegrationTests], which shares this context. */
            @Bean
            fun activity() = FakeMemberActivity()
        }

        private companion object {
            const val NOTICE = 60L
        }
    }

package com.finaxis.platform.shares.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.records.AuditEventRecord
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_CAPITAL_TOTAL
import com.finaxis.platform.shares.ShareAccountFixture
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.ShareProductFixture.PackFlags
import com.finaxis.platform.shares.adapter.outbound.persistence.JooqSharePersonalData
import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.SharePermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Full-stack proof of `/api/v1/share-transfers` (#556, ADR 0064 S16, S17, S19, S20): what a
 * transfer moves, who decides it, and what the pack, the by-laws and the product's terms refuse.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class ShareTransferApiIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        private val apiJsonCodec: ApiJsonCodec,
        database: IsolatedPostgresDatabase,
        context: ApplicationContext,
    ) {
        private val fixture = ShareAccountFixture(context, dsl, database)
        private val personalData = context.getBean(JooqSharePersonalData::class.java)
        private val transactionManager = context.getBean(PlatformTransactionManager::class.java)

        @Test
        fun `an approval with the committee's minute moves the shares at once`() {
            val society = society()
            val giver = holder(society, "M-0001", "1500")
            val receiver = fixture.member(society, "M-0002")
            val (asker, checker) = society.officer() to society.officer()

            val asked = request(asker, giver, receiver, "500", "Asked for by Asha").expect(201)
            assertEquals("PENDING", asked.text("status"))
            assertNoTypedReason(asked)
            assertEquals("500.00", asked.text("amount"))
            assertEquals("1500.00", paid(giver))
            refused(403, "shares.transfer_self_decision") { approve(asker, asked.id()) }
            assertEquals("DENIED", audits(society, "share_transfer.approve").single().outcome)

            val key = uuidV7()
            val approved = approve(checker, asked.id(), key = key).expect(200)

            assertEquals("APPROVED", approved.text("status"))
            assertNoTypedReason(approved)
            assertEquals("false", approved.text("self_approved"))
            assertEquals("MC/2026/11 item 4", approved.text("committee_minute_reference"))
            assertEquals(MET_ON, approved.text("committee_met_on"))
            assertEquals(accountOf(receiver).toString(), approved.text("to_account_id"))
            assertEquals(listOf("1000.00", "500.00"), listOf(giver, receiver).map(::paid))
            assertEquals(0, "1500".toBigDecimal().compareTo(total(society)))
            assertEquals("M-0002-ORD", account(receiver).accountNumber)
            assertEquals(listOf("TRANSFER_OUT", "CONTRIBUTION"), movements(checker, giver))
            assertEquals(listOf("TRANSFER_IN"), movements(checker, receiver))
            assertEquals(1, journals(society, "Share transfer").size)

            assertEquals(approved, approve(checker, asked.id(), key = key).expect(200))
            assertEquals("500.00", paid(receiver), "a repeat moves nothing")
            refused(409, "shares.transfer_not_pending") { approve(checker, asked.id()) }
            assertNothingTyped(society, "Asha", "MC/2026/11")
        }

        @Test
        fun `with the switch off the asker approves, marked HIGH as their own approval`() {
            val society = society()
            fixture.switchTransfers(society, on = false)
            val giver = holder(society, "M-0001", "1500")
            val receiver = fixture.member(society, "M-0002")
            val asker = society.officer()
            val asked = request(asker, giver, receiver).expect(201).id()

            // Rejecting one's own request stays a withdrawal.
            refused(403, "shares.transfer_self_decision") { reject(asker, asked) }
            val approved = approve(asker, asked).expect(200)

            assertEquals("true", approved.text("self_approved"))
            val audit = audits(society, "share_transfer.approve").single()
            assertEquals("HIGH", audit.severity)
            assertContains(audit.metadataJsonb.toString(), "selfApproved")
        }

        @Test
        fun `a transfer is rejected with a reason or withdrawn by who asked`() {
            val society = society()
            val giver = holder(society, "M-0001", "1500")
            val receiver = fixture.member(society, "M-0002")
            val (asker, checker) = society.officer() to society.officer()
            val first = request(asker, giver, receiver).expect(201).id()
            val second = request(asker, giver, receiver).expect(201).id()

            reject(checker, first, " ").expect(400)
            val rejected = reject(checker, first, "The committee said no").expect(200)
            assertNoTypedReason(rejected)
            refused(403, "shares.transfer_not_requester") { withdraw(checker, second) }
            val withdrawn = withdraw(asker, second).expect(200)
            assertNoTypedReason(withdrawn)
            assertEquals("WITHDRAWN", withdrawn.text("status"))
            refused(409, "shares.transfer_not_pending") { withdraw(asker, second) }

            assertEquals("1500.00", paid(giver))
            val page = get(asker, TRANSFERS).expect(200).items()
            assertEquals(listOf("WITHDRAWN", "REJECTED"), page.map { it.text("status") })
            val one = get(asker, "$TRANSFERS?status=REJECTED").expect(200).items().single()
            assertEquals(rejected.id(), one.id())
            assertEquals("The committee said no", one.text("decision_reason"))
            assertEquals(one, get(asker, "$TRANSFERS/$first").expect(200))
        }

        @Test
        fun `shares may be meant for an applicant and wait for their admission`() {
            val society = society()
            val giver = holder(society, "M-0001", "1500")
            val applicant = fixture.member(society, null, "DRAFT")
            val officer = society.officer()
            val asked = request(officer, giver, applicant).expect(201).id()
            val checker = society.officer()

            refused(409, "shares.transferee_not_active") { approve(checker, asked) }
            assertEquals("1500.00", paid(giver))
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, "ACTIVE")
                .set(MEMBER.MEMBER_NUMBER, "M-0002")
                .set(MEMBER.ADMITTED_ON, society.tenant.today)
                .where(MEMBER.ID.eq(applicant))
                .execute()

            approve(checker, asked).expect(200)
            assertEquals("500.00", paid(applicant))
            val dormant = fixture.member(society, "M-0003", "DORMANT")
            refused(409, "shares.transferee_not_active") { request(officer, giver, dormant) }
        }

        @Test
        fun `the pack and the product's terms decide whether shares are transferred`() {
            val silent = fixture.society()
            val barred = society(allowed = false)
            listOf(
                silent to "regulatory.parameter_missing",
                barred to "shares.transfer_not_allowed",
            ).forEach { (society, code) ->
                val giver = holder(society, "M-0001", "1500")
                val receiver = fixture.member(society, "M-0002")
                refused(409, code) { request(society.officer(), giver, receiver) }
            }
            val society = society()
            val fixed = fixture.product(society.tenant, "FIX", transferable = false)
            val giver = fixture.member(society, "M-0001")
            fixture.contribute(society, giver, "1500", product = fixed)
            refused(409, "shares.product_not_transferable") {
                request(society.officer(), giver, fixture.member(society, "M-0002"))
            }
        }

        @Test
        fun `shares are held for the months the pack asks before they are given`() {
            val society = society(months = 24)
            val giver = holder(society, "M-0001", "1500")
            val receiver = fixture.member(society, "M-0002")
            val officer = society.officer()
            val twoYearsAgo = society.tenant.today.minusMonths(24)

            fixture.paidSince(giver, twoYearsAgo.plusDays(1))
            refused(409, "shares.transfer_held_too_short") { request(officer, giver, receiver) }
            fixture.paidSince(giver, twoYearsAgo)
            fixture.contribute(society, giver, "300")

            refused(409, "shares.transfer_below_minimum") {
                request(officer, giver, receiver, "1500")
            }
            // The newer payment stays behind: 1500 have been held long enough, 1501 have not.
            fixture.contribute(society, giver, "1200")
            request(officer, giver, receiver, "1500").expect(201)
            refused(409, "shares.transfer_held_too_short") {
                request(officer, giver, receiver, "1501")
            }
        }

        @Test
        fun `a member keeps the required shares unless they are leaving`() {
            val society = society()
            val giver = holder(society, "M-0001", "1500")
            val receiver = fixture.member(society, "M-0002")
            val officer = society.officer()

            refused(409, "shares.transfer_below_minimum") {
                request(officer, giver, receiver, "500.01")
            }
            refused(409, "shares.transfer_exceeds_balance") {
                request(officer, giver, receiver, "1500.01")
            }
            setStatus(giver, "EXITING")
            val asked = request(officer, giver, receiver, "1500").expect(201).id()
            setStatus(giver, "ACTIVE")
            refused(409, "shares.transfer_below_minimum") { approve(society.officer(), asked) }
            setStatus(giver, "EXITING")
            approve(society.officer(), asked).expect(200)
            assertEquals("0.00", paid(giver))

            // A voluntary product is kept at its minimum or given away whole.
            val voluntary = fixture.product(society.tenant, "VOL", ShareClass.VOLUNTARY)
            val saver = fixture.member(society, "M-0003")
            fixture.contribute(society, saver, "1500", product = voluntary)
            refused(409, "shares.transfer_below_minimum") {
                request(officer, saver, receiver, "600")
            }
            request(officer, saver, receiver, "1500").expect(201)
        }

        @Test
        fun `a receiver never passes the ownership cap`() {
            val society = society(cap = "50")
            val members = (1..4).map { holder(society, "M-000$it", "1000") }
            fixture.contribute(society, members.first(), "1000")
            val officer = society.officer()

            // They would hold 2000 of 5000, then 3500 of 6500.
            request(officer, members.first(), members.last(), "1000").expect(201)
            fixture.contribute(society, members.first(), "1000")
            fixture.contribute(society, members.last(), "500")
            refused(422, "shares.ownership_cap_exceeded") {
                request(officer, members.first(), members.last(), "2000")
            }
        }

        @Test
        fun `a request names a real receiver, an amount and a reason`() {
            val society = society()
            val giver = holder(society, "M-0001", "1500")
            val receiver = fixture.member(society, "M-0002")
            val officer = society.officer()

            refused(422, "shares.transfer_to_self") { request(officer, giver, giver) }
            refused(422, "shares.transferee_unknown") { request(officer, giver, uuidV7()) }
            refused(422, "shares.amount_invalid") { request(officer, giver, receiver, "0") }
            request(officer, giver, receiver, "-5").expect(400)
            request(officer, giver, receiver, reason = " ").expect(400)
            val asked = request(officer, giver, receiver).expect(201).id()
            val checker = society.officer()
            approve(checker, asked, minute = " ").expect(400)
            refused(422, "shares.committee_minute_invalid") {
                approve(checker, asked, metOn = society.tenant.today.plusDays(1))
            }
            setStatus(giver, "EXITED")
            refused(409, "shares.member_not_eligible") { approve(checker, asked) }
        }

        @Test
        fun `accounts of two branches get a journal each and the giver's branch decides`() {
            val society = society()
            val two = fixture.branch(society.id, "TWO")
            val giver = holder(society, "M-0001", "1500")
            val receiver = fixture.member(society, "M-0002", branch = two)
            val here = society.officer(branch = society.branch)
            val there = society.officer(branch = two)
            val asked = request(here, giver, receiver).expect(201).id()

            assertEquals(emptyList(), get(there, TRANSFERS).expect(200).items())
            get(there, "$TRANSFERS/$asked").expect(403)
            request(there, giver, receiver).expect(403)
            approve(there, asked).expect(403)
            get(society().officer(), "$TRANSFERS/$asked").expect(404)

            fixture.linkBranches(society)
            assertContains(
                approve(society.officer(), asked).expect(403).text("detail"),
                "journal.post_inter_branch",
            )
            approve(society.officer("journal.post_inter_branch"), asked).expect(200)

            assertEquals(listOf("1000.00", "500.00"), listOf(giver, receiver).map(::paid))
            assertEquals(two, account(receiver).branchId)
            assertEquals(setOf(society.branch, two), journals(society, "Share transfer").toSet())
        }

        @Test
        fun `only a holder of the permission asks or approves`() {
            val society = society()
            val giver = holder(society, "M-0001", "1500")
            val receiver = fixture.member(society, "M-0002")
            val asked = request(society.officer(), giver, receiver).expect(201).id()
            val viewer = society.token(fixture.officer(society.id, SharePermissions.ACCOUNT_VIEW))

            get(viewer, "$TRANSFERS/$asked").expect(200)
            request(viewer, giver, receiver).expect(403)
            listOf(approve(viewer, asked), reject(viewer, asked), withdraw(viewer, asked))
                .forEach { it.expect(403) }
            get(society.token(fixture.products.outsider()), TRANSFERS).expect(403)
        }

        @Test
        fun `what was typed about a transfer is exported and erased with either person`() {
            val society = society()
            val giver = holder(society, "M-0001", "1500")
            val receiver = fixture.member(society, "M-0002")
            val asker = society.officer()
            val asked = request(asker, giver, receiver, reason = "For Asha").expect(201).id()
            approve(society.officer(), asked).expect(200)

            listOf(giver, receiver).forEach {
                assertEquals(listOf("For Asha"), notes(society, it))
            }
            TransactionTemplate(transactionManager).executeWithoutResult {
                personalData.erase(society.id, receiver, society.poster)
            }

            assertEquals(listOf("[erased]"), notes(society, giver))
            val left = get(asker, "$TRANSFERS/$asked").expect(200)
            assertEquals("500.00", left.text("amount"))
        }

        @Test
        fun `a transfer offered to a member is in their export before any account is`() {
            val society = society()
            val giver = holder(society, "M-0001", "1500")
            val receiver = fixture.member(society, "M-0002")
            val asker = society.officer()
            val refused = request(asker, giver, receiver, reason = "For Asha").expect(201).id()
            reject(society.officer(), refused).expect(200)
            request(asker, giver, receiver, reason = "For Asha again").expect(201)

            val offers = personalData.of(society.id, receiver)

            assertEquals(listOf("SHARE_TRANSFER_REQUEST"), offers.map { it.kind }.distinct())
            assertEquals(listOf(null, null), offers.map { it.accountNumber })
            assertEquals(
                listOf("REJECTED" to "For Asha", "PENDING" to "For Asha again"),
                offers.map { offer -> offer.entries.single().let { it.type to it.reason } },
            )
            assertEquals(1, offers.first().notes.size)
            // The giver's own export already shows both, from their account.
            assertEquals(1, personalData.of(society.id, giver).size)
        }

        private fun notes(
            society: Society,
            member: UUID,
        ) = personalData.of(society.id, member).single().notes

        /** A society that may transfer shares after [months], or may not. */
        private fun assertNoTypedReason(answer: JsonNode) =
            listOf("request_reason", "decision_reason").forEach {
                assertFalse(answer.has(it), "$it in $answer")
            }

        private fun society(
            cap: String = "100",
            allowed: Boolean = true,
            months: Int = 0,
        ) = fixture.society(
            PackFlags(maxOwnership = cap, transferAllowed = allowed, minHoldingMonths = months),
        )

        private fun holder(
            society: Society,
            number: String,
            amount: String,
        ): UUID = fixture.member(society, number).also { fixture.contribute(society, it, amount) }

        private fun setStatus(
            member: UUID,
            status: String,
        ) {
            dsl
                .update(MEMBER)
                .set(MEMBER.STATUS, status)
                .set(
                    MEMBER.EXITED_ON,
                    if (status == "EXITED") LocalDate.parse("2093-06-01") else null,
                ).where(MEMBER.ID.eq(member))
                .execute()
        }

        private fun account(member: UUID) =
            dsl.fetchSingle(SHARE_ACCOUNT, SHARE_ACCOUNT.MEMBER_ID.eq(member))

        private fun accountOf(member: UUID): UUID = account(member).id!!

        private fun paid(member: UUID): String {
            val organisation = account(member).organisationId!!
            return personalData
                .of(organisation, member)
                .single()
                .entries
                .sumOf { it.amount }
                .setScale(2)
                .toPlainString()
        }

        private fun total(society: Society) =
            dsl
                .fetchSingle(
                    SHARE_CAPITAL_TOTAL,
                    SHARE_CAPITAL_TOTAL.ORGANISATION_ID.eq(society.id),
                ).paidAmount!!

        /** The branches of [society]'s journals whose narrative starts with [narrative]. */
        private fun journals(
            society: Society,
            narrative: String,
        ): List<UUID?> =
            dsl
                .select(JOURNAL_ENTRY.BRANCH_ID)
                .from(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id))
                .and(JOURNAL_ENTRY.NARRATIVE.startsWith(narrative))
                .fetch(JOURNAL_ENTRY.BRANCH_ID)

        private fun movements(
            by: AppPrincipalAuthenticationToken,
            member: UUID,
        ): List<String> =
            get(by, "${ApiPaths.SHARE_ACCOUNTS}/${accountOf(member)}/movements")
                .expect(200)
                .items()
                .map { it.text("movement_type") }

        private fun audits(
            society: Society,
            action: String,
        ): List<AuditEventRecord> =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.id))
                .and(AUDIT_EVENT.ACTION.eq(action))
                .fetch()

        /** No audit row and no journal of [society] holds what a person typed. */
        private fun assertNothingTyped(
            society: Society,
            vararg texts: String,
        ) {
            val written =
                listOf("request", "approve")
                    .flatMap { audits(society, "share_transfer.$it") }
                    .plus(audits(society, "share_movement.transfer"))
                    .joinToString { "${it.metadataJsonb} ${it.reason}" } +
                    dsl
                        .select(JOURNAL_ENTRY.NARRATIVE)
                        .from(JOURNAL_ENTRY)
                        .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id))
                        .fetch(JOURNAL_ENTRY.NARRATIVE)
            texts.forEach { assertTrue(it !in written, it) }
        }

        @Suppress("LongParameterList") // Named at each call; most take the defaults.
        private fun request(
            by: AppPrincipalAuthenticationToken,
            from: UUID,
            to: UUID,
            amount: String = "500",
            reason: String = "Asked in writing",
        ) = post(
            by,
            TRANSFERS,
            mapOf(
                "from_account_id" to accountOf(from),
                "to_member_id" to to,
                "amount" to amount,
                "reason" to reason,
            ),
        )

        @Suppress("LongParameterList") // Named at each call; most take the defaults.
        private fun approve(
            by: AppPrincipalAuthenticationToken,
            transfer: UUID,
            minute: String = "MC/2026/11 item 4",
            metOn: LocalDate = LocalDate.parse("2093-05-30"),
            key: UUID = uuidV7(),
        ) = post(
            by,
            "$TRANSFERS/$transfer/approve",
            mapOf(
                "committee_minute_reference" to minute,
                "committee_met_on" to metOn.format(DateTimeFormatter.ofPattern("dd-MM-yyyy")),
            ),
            key,
        )

        private fun reject(
            by: AppPrincipalAuthenticationToken,
            transfer: UUID,
            reason: String = "No",
        ) = post(by, "$TRANSFERS/$transfer/reject", mapOf("reason" to reason))

        private fun withdraw(
            by: AppPrincipalAuthenticationToken,
            transfer: UUID,
        ) = post(by, "$TRANSFERS/$transfer/withdraw", null)

        private fun post(
            by: AppPrincipalAuthenticationToken,
            path: String,
            body: Map<String, Any?>?,
            key: UUID = uuidV7(),
        ): ResultActionsDsl =
            mockMvc.post(path) {
                with(authentication(by))
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, key.toString())
                contentType = MediaType.APPLICATION_JSON
                content = body?.let(apiJsonCodec.mapper::writeValueAsString).orEmpty()
            }

        private fun get(
            by: AppPrincipalAuthenticationToken,
            path: String,
        ): ResultActionsDsl = mockMvc.get(path) { with(authentication(by)) }

        private fun refused(
            status: Int,
            code: String,
            request: () -> ResultActionsDsl,
        ) = assertEquals(code, request().expect(status).text("code"))

        private fun ResultActionsDsl.expect(expected: Int): JsonNode {
            val response = andReturn().response
            assertEquals(expected, response.status, response.contentAsString)
            return apiJsonCodec.mapper.readTree(response.contentAsString)
        }

        private fun JsonNode.items(): List<JsonNode> = required("items").values().toList()

        private fun JsonNode.text(field: String): String = required(field).asString()

        private fun JsonNode.id(): UUID = UUID.fromString(text("id"))

        /** Someone who may ask for and approve transfers, tenant-wide or at [branch] only. */
        private fun Society.officer(
            vararg more: String,
            branch: UUID? = null,
        ) = token(
            fixture.officer(
                id,
                SharePermissions.TRANSFER_REQUEST,
                SharePermissions.TRANSFER_APPROVE,
                *more,
                branch = branch,
            ),
            session = branch ?: this.branch,
        )

        private fun Society.token(
            user: UUID,
            session: UUID = branch,
        ) = AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = user,
                keycloakSubject = "subject-$user",
                organisationId = id,
                membershipId = uuidV7(),
                branchId = session,
                email = "$user@shares.test",
                fullName = "Share test",
                permissions =
                    setOf(
                        SharePermissions.ACCOUNT_VIEW,
                        SharePermissions.TRANSFER_REQUEST,
                        SharePermissions.TRANSFER_APPROVE,
                    ),
            ),
        )

        private companion object {
            const val TRANSFERS = ApiPaths.SHARE_TRANSFERS
            const val MET_ON = "30-05-2093"
        }
    }

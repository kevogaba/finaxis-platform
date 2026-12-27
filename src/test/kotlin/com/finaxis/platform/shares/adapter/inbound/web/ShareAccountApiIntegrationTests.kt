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
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT_VERSION
import com.finaxis.platform.member.MemberDataEraser
import com.finaxis.platform.member.MemberHoldings
import com.finaxis.platform.shares.ShareAccountFixture
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.adapter.outbound.persistence.JooqSharePersonalData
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
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Full-stack proof of `/api/v1/share-accounts`, `/share-movements` and `/share-reversals` (#554,
 * ADR 0064 S17-S19): who reads an account, and who may reverse a payment with the tenant's switch
 * off and on.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class ShareAccountApiIntegrationTests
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
        fun `an account shows its balance, whole shares and movements`() {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            fixture.contribute(society, member, "1000", "receipt-1")
            fixture.contribute(society, member, "19.99", "receipt-2")
            val reader = society.officerWith(SharePermissions.ACCOUNT_VIEW)

            val listed = get(reader, "$ACCOUNTS?member_id=$member").expect(200).items().single()
            assertEquals("M-0001-ORD", listed.text("account_number"))
            assertEquals("1019.99", listed.text("paid_amount"))
            assertEquals("50", listed.text("full_shares"))
            assertEquals("OPEN", listed.text("status"))
            assertEquals(listed, get(reader, "$ACCOUNTS/${listed.id()}").expect(200))

            val movements = get(reader, "$ACCOUNTS/${listed.id()}/movements").expect(200).items()
            assertEquals(listOf("19.99", "1000.00"), movements.map { it.text("amount") })
            assertEquals("receipt-2", movements.first().text("source_reference"))

            // With no terms in force there is no par value to count shares by.
            dsl
                .update(SHARE_PRODUCT_VERSION)
                .set(SHARE_PRODUCT_VERSION.STATUS, "SUPERSEDED")
                .set(SHARE_PRODUCT_VERSION.EFFECTIVE_TO, SHARE_PRODUCT_VERSION.EFFECTIVE_FROM)
                .where(SHARE_PRODUCT_VERSION.SHARE_PRODUCT_ID.eq(society.product))
                .execute()
            advanceBusinessDate(society)
            val unpriced = get(reader, "$ACCOUNTS/${listed.id()}").expect(200)
            assertTrue(unpriced.path("full_shares").isMissingNode || unpriced["full_shares"].isNull)
        }

        @Test
        fun `the filters narrow the list and a branch officer sees their branch alone`() {
            val society = fixture.society()
            val two = fixture.branch(society.id, "TWO")
            val here = fixture.member(society, "M-0001")
            val there = fixture.member(society, "M-0002", branch = two)
            listOf(here, there).forEach { fixture.contribute(society, it, "1000") }
            val all = society.officerWith(SharePermissions.ACCOUNT_VIEW)
            val officer = society.officerWith(SharePermissions.ACCOUNT_VIEW, branch = two)

            fun numbers(
                by: AppPrincipalAuthenticationToken,
                query: String = "",
            ) = get(by, "$ACCOUNTS?size=10$query").expect(200).items().map {
                it.text("account_number")
            }
            assertEquals(listOf("M-0001-ORD", "M-0002-ORD"), numbers(all))
            assertEquals(listOf("M-0002-ORD"), numbers(all, "&branch_id=$two"))
            assertEquals(emptyList(), numbers(all, "&status=CLOSED"))
            assertEquals(2, numbers(all, "&share_product_id=${society.product}").size)
            assertEquals(listOf("M-0002-ORD"), numbers(officer))

            get(officer, "$ACCOUNTS?branch_id=${society.branch}").expect(403)
            val hidden = accountOf(here)
            listOf("$ACCOUNTS/$hidden", "$ACCOUNTS/$hidden/movements", "$ACCOUNTS/${uuidV7()}")
                .forEach { get(officer, it).expect(403) }
            val outsider = society.token(fixture.products.outsider())
            listOf(ACCOUNTS, "$ACCOUNTS/$hidden", REVERSALS).forEach {
                get(outsider, it).expect(403)
            }
            val other = fixture.society()
            val stranger = other.officerWith(SharePermissions.ACCOUNT_VIEW)
            get(stranger, "$ACCOUNTS/$hidden").expect(404)
        }

        @Test
        fun `with the switch off one person reverses, marked HIGH as their own approval`() {
            val society = fixture.society()
            fixture.switchReversals(society, on = false)
            val member = fixture.member(society, "M-0001")
            val movement = paid(society, member, "1000")
            val reverser = society.reverser()

            val reversed = reverse(reverser, movement, "Wrong member").expect(201)

            assertEquals("APPROVED", reversed.text("status"))
            assertEquals("true", reversed.text("self_approved"))
            assertNoTypedReason(reversed)
            val stored = get(reverser, "$REVERSALS/${reversed.id()}").expect(200)
            assertEquals("Wrong member", stored.text("request_reason"))
            assertEquals("0.00", account(reverser, member).text("paid_amount"))
            val rows = get(reverser, "$ACCOUNTS/${accountOf(member)}/movements").expect(200).items()
            assertEquals(listOf("REVERSAL", "CONTRIBUTION"), rows.map { it.text("movement_type") })
            assertEquals("-1000.00", rows.first().text("amount"))
            assertEquals(rows.first().id().toString(), rows.last().text("reversed_by_movement_id"))
            assertEquals(movement.toString(), rows.first().text("reverses_movement_id"))

            val approval = audits(society, "share_reversal.approve").single()
            assertEquals("HIGH", approval.severity)
            assertContains(approval.metadataJsonb.toString(), "selfApproved")
            val written =
                listOf("share_reversal.approve", "share_movement.reverse")
                    .flatMap { audits(society, it) }
                    .joinToString { it.toString() }
            assertTrue("Wrong member" !in written, "no typed reason is audited")
            assertTrue("Wrong member" !in narratives(society), "nor put in the ledger")
            refused(409, "shares.movement_already_reversed") { reverse(reverser, movement) }
        }

        @Test
        fun `a share journal is not reversed in accounting alone`() {
            val society = fixture.society()
            fixture.switchReversals(society, on = false)
            val member = fixture.member(society, "M-0001")
            val movement = paid(society, member, "1000")
            val journal =
                dsl.fetchValue(
                    SHARE_MOVEMENT.JOURNAL_ENTRY_ID,
                    SHARE_MOVEMENT.ID.eq(movement),
                )
            val reverser = society.reverser()

            refused(422, "accounting.module_journal_not_reversible") {
                post(
                    reverser,
                    "${ApiPaths.ACCOUNTING_JOURNALS}/$journal/reversal",
                    mapOf("reason" to "Entered twice"),
                )
            }

            assertEquals("1000.00", account(reverser, member).text("paid_amount"))
            reverse(reverser, movement).expect(201)
        }

        @Test
        fun `the person who posted a payment never reverses it, whatever the switch says`() {
            val society = fixture.society()
            fixture.switchReversals(society, on = false)
            val member = fixture.member(society, "M-0001")
            // Before the payment: it caches what the poster may do.
            fixture.grantReversal(society, society.poster)
            val movement = paid(society, member, "1000")
            val poster = society.token(society.poster)

            refused(403, "accounting.journal_self_reversal") { reverse(poster, movement) }

            assertEquals("1000.00", account(poster, member).text("paid_amount"))
            fixture.switchReversals(society, on = true)
            val asked = reverse(poster, movement).expect(201)
            assertEquals("PENDING", asked.text("status"))
            decide(society.reverser(), asked.id(), "approve").expect(200)
            assertEquals("0.00", account(poster, member).text("paid_amount"))
        }

        @Test
        fun `unless the tenant switched it off, a second person decides`() {
            val society = fixture.society()
            val member = fixture.member(society, "M-0001")
            val movement = paid(society, member, "1000")
            val (asker, checker) = society.reverser() to society.reverser()

            val asked = reverse(asker, movement, "Wrong member").expect(201)
            assertEquals("PENDING", asked.text("status"))
            assertNoTypedReason(asked)
            assertEquals("1000.00", account(asker, member).text("paid_amount"))
            refused(409, "shares.reversal_pending_exists") { reverse(checker, movement) }
            listOf("approve", "reject").forEach { verb ->
                refused(403, "shares.reversal_self_decision") { decide(asker, asked.id(), verb) }
                val denied = audits(society, "share_reversal.$verb").single()
                assertEquals("DENIED", denied.outcome)
                assertTrue("shares.reversal_self_decision" in denied.metadataJsonb.toString())
            }
            refused(403, "shares.reversal_not_proposer") {
                decide(checker, asked.id(), "withdraw")
            }

            val rejected = decide(checker, asked.id(), "reject", "Receipt is right").expect(200)
            assertNoTypedReason(rejected)
            refused(409, "shares.reversal_not_pending") { decide(checker, asked.id(), "approve") }
            val withdrawn = reverse(asker, movement).expect(201).id()
            assertNoTypedReason(decide(asker, withdrawn, "withdraw").expect(200))

            val again = reverse(asker, movement).expect(201).id()
            val approved = decide(checker, again, "approve").expect(200)
            assertEquals("false", approved.text("self_approved"))
            assertNoTypedReason(approved)
            assertEquals("0.00", account(asker, member).text("paid_amount"))
            val page = get(asker, REVERSALS).expect(200).items()
            assertEquals(
                listOf("APPROVED", "WITHDRAWN", "REJECTED"),
                page.map { it.text("status") },
            )
            val one = get(asker, "$REVERSALS?status=REJECTED").expect(200).items().single()
            assertEquals(asked.id(), one.id())
            assertEquals("Wrong member", one.text("request_reason"))
            assertEquals("Receipt is right", one.text("decision_reason"))
            assertEquals(one, get(asker, "$REVERSALS/${asked.id()}").expect(200))
        }

        @Test
        fun `switching the second person off lets the asker approve what is pending`() {
            val society = fixture.society()
            fixture.switchReversals(society, on = true)
            val member = fixture.member(society, "M-0001")
            val asker = society.reverser()
            val asked = reverse(asker, paid(society, member, "1000")).expect(201).id()

            fixture.switchReversals(society, on = false)
            // Rejecting one's own request stays a withdrawal.
            refused(403, "shares.reversal_self_decision") { decide(asker, asked, "reject") }
            val approved = decide(asker, asked, "approve").expect(200)

            assertEquals("true", approved.text("self_approved"))
        }

        @Test
        fun `a reversal needs a reason, the permission and an account that still holds it`() {
            val society = fixture.society()
            fixture.switchReversals(society, on = false)
            val two = fixture.branch(society.id, "TWO")
            val member = fixture.member(society, "M-0001")
            val movement = paid(society, member, "1000")
            val reverser = society.reverser()

            reverse(reverser, movement, " ").expect(400)
            reverse(reverser, movement, "x".repeat(501)).expect(400)
            reverse(reverser, uuidV7()).expect(404)
            reverse(society.officerWith(SharePermissions.ACCOUNT_VIEW), movement).expect(403)
            reverse(society.reverser(two), movement).expect(403)
            reverse(fixture.society().reverser(), movement).expect(404)

            val key = uuidV7()
            val first = reverse(reverser, movement, key = key).expect(201)
            assertEquals(first, reverse(reverser, movement, key = key).expect(201))
            val reversal =
                dsl.fetchSingle(SHARE_MOVEMENT, SHARE_MOVEMENT.REVERSES_MOVEMENT_ID.eq(movement))
            refused(422, "shares.movement_not_reversible") { reverse(reverser, reversal.id!!) }
        }

        @Test
        fun `an export holds the member's shares and an erasure leaves only the figures`() {
            val society = fixture.society()
            fixture.switchReversals(society, on = false)
            val member = fixture.member(society, "M-0001")
            val bystander = fixture.member(society, "M-0002")
            val reverser = society.reverser()
            listOf(member, bystander).forEach {
                reverse(reverser, paid(society, it, "1000"), "Paid for Asha").expect(201)
            }
            assertIs<MemberHoldings>(personalData)
            assertIs<MemberDataEraser>(personalData)

            val before = personalData.of(society.id, member).single()
            assertEquals("M-0001-ORD", before.accountNumber)
            assertEquals(listOf("1000.00", "-1000.00"), before.entries.map { "${it.amount}" })
            assertEquals(listOf(null, "Paid for Asha"), before.entries.map { it.reason })
            assertEquals(listOf("Paid for Asha"), before.notes)

            TransactionTemplate(transactionManager).executeWithoutResult {
                personalData.erase(society.id, member, society.poster)
            }

            val after = personalData.of(society.id, member).single()
            assertEquals(before.entries.map { it.amount }, after.entries.map { it.amount })
            assertEquals(listOf(null, "[erased]"), after.entries.map { it.reason })
            assertEquals(listOf("[erased]"), after.notes)
            assertEquals(
                listOf("Paid for Asha"),
                personalData.of(society.id, bystander).single().notes,
            )
        }

        private fun assertNoTypedReason(answer: JsonNode) =
            listOf("request_reason", "decision_reason").forEach {
                assertFalse(answer.has(it), "$it in $answer")
            }

        private fun advanceBusinessDate(society: Society) {
            dsl
                .update(BUSINESS_DATE)
                .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, society.tenant.today.plusDays(1))
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(society.id))
                .execute()
        }

        private fun paid(
            society: Society,
            member: UUID,
            amount: String,
        ): UUID {
            val receipt = fixture.contribute(society, member, amount)
            return dsl
                .fetchSingle(
                    SHARE_MOVEMENT,
                    SHARE_MOVEMENT.JOURNAL_ENTRY_ID.eq(receipt.journalEntryId),
                ).id!!
        }

        private fun accountOf(member: UUID): UUID =
            dsl.fetchSingle(SHARE_ACCOUNT, SHARE_ACCOUNT.MEMBER_ID.eq(member)).id!!

        private fun account(
            by: AppPrincipalAuthenticationToken,
            member: UUID,
        ) = get(by, "$ACCOUNTS/${accountOf(member)}").expect(200)

        private fun narratives(society: Society): String =
            dsl
                .select(JOURNAL_ENTRY.NARRATIVE)
                .from(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id))
                .fetch(JOURNAL_ENTRY.NARRATIVE)
                .joinToString()

        private fun audits(
            society: Society,
            action: String,
        ): List<AuditEventRecord> =
            dsl
                .selectFrom(AUDIT_EVENT)
                .where(AUDIT_EVENT.ORGANISATION_ID.eq(society.id))
                .and(AUDIT_EVENT.ACTION.eq(action))
                .fetch()

        private fun reverse(
            by: AppPrincipalAuthenticationToken,
            movement: UUID,
            reason: String = "Entered twice",
            key: UUID = uuidV7(),
        ) = post(by, "$MOVEMENTS/$movement/reversals", mapOf("reason" to reason), key)

        private fun decide(
            by: AppPrincipalAuthenticationToken,
            reversal: UUID,
            verb: String,
            reason: String = "No",
        ) = post(
            by,
            "$REVERSALS/$reversal/$verb",
            if (verb == "reject") mapOf("reason" to reason) else null,
        )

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

        /** Someone who may reverse, in the ledger too, tenant-wide or at [at] only. */
        private fun Society.reverser(at: UUID? = null) =
            officerWith(SharePermissions.MOVEMENT_REVERSE, "journal.reverse", branch = at)

        private fun Society.officerWith(
            vararg codes: String,
            branch: UUID? = null,
        ) = token(fixture.officer(id, *codes, branch = branch))

        private fun Society.token(user: UUID) =
            AppPrincipalAuthenticationToken(
                AppPrincipal(
                    userId = user,
                    keycloakSubject = "subject-$user",
                    organisationId = id,
                    membershipId = uuidV7(),
                    branchId = branch,
                    email = "$user@shares.test",
                    fullName = "Share test",
                    permissions =
                        setOf(
                            SharePermissions.ACCOUNT_VIEW,
                            SharePermissions.MOVEMENT_REVERSE,
                            "journal.reverse",
                        ),
                ),
            )

        private companion object {
            const val ACCOUNTS = ApiPaths.SHARE_ACCOUNTS
            const val MOVEMENTS = ApiPaths.SHARE_MOVEMENTS
            const val REVERSALS = ApiPaths.SHARE_REVERSALS
        }
    }

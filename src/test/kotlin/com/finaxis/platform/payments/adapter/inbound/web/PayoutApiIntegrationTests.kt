package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.payments.PayoutTicket
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.payments.PayoutFixture
import com.finaxis.platform.payments.PayoutFixture.Payer
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.TestPayoutSource
import com.finaxis.platform.payments.adapter.inbound.jobrunr.IssuePayoutBatchJobRequest
import com.finaxis.platform.payments.adapter.inbound.jobrunr.IssuePayoutBatchJobRequestHandler
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Full-stack proof of payouts (#572, ADR 0067 M1, M4, M7): what a product owes is taken on once,
 * approved by a second person, posted once, put in one file, and given back once if it fails.
 */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class PayoutApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        private val issuing: IssuePayoutBatchJobRequestHandler,
        private val source: TestPayoutSource,
        context: ApplicationContext,
    ) {
        private val fixture = PayoutFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val payouts = PayoutRequests(requests)

        /** A society with a bank account and one member who is paid on theirs. */
        private data class Setting(
            val payer: Payer,
            val bank: UUID,
            val member: UUID,
        )

        @Test
        fun `a batch goes from what is owed to one file and to settled`() =
            with(requests) {
                val (payer, bank, member) = setting()
                val first = fixture.owe(payer, member, "loan-1")
                val second = fixture.owe(payer, member, "loan-2", "20")
                assertEquals(listOf("P00000001", "P00000002"), numbers(first, second))

                val batch = payouts.prepare(payer, bank).expect(201)
                assertEquals("2", batch.text("payout_count"))
                assertEquals("1520.50", batch.text("total_amount"))
                payouts.batch(payer.maker(), batch.id(), "export").refused(409, BATCH_STATE)
                payouts.batch(payer.checker(), batch.id(), "approve").expect(200)
                payouts
                    .batch(payer.maker(), batch.id(), "export")
                    .refused(409, "payments.payout_batch_not_issued")

                repeat(2) { issue(payer, batch.id()) }
                assertBalances(payer, bank = "-1520.5", clearing = "0", owed = "1520.5")
                payouts
                    .payout(payer.maker(), first.payoutId, "confirm")
                    .refused(409, BATCH_STATE)
                payouts.batch(payer.maker(), batch.id(), "export").expect(200)
                payouts.batch(payer.maker(), batch.id(), "export").refused(409, BATCH_STATE)
                assertEquals(
                    "Asha Mwangi,0110234567,1500.50,P00000001\r\n" +
                        "Asha Mwangi,0110234567,20.00,P00000002\r\n",
                    file(payer.maker(), batch.id()),
                )

                val reference = mapOf("external_reference" to "FT1")
                val confirmed =
                    payouts
                        .payout(payer.maker(), first.payoutId, "confirm", reference)
                        .expect(200)
                assertEquals("CONFIRMED", confirmed.text("status"))
                assertEquals("FT1", confirmed.text("external_reference"))
                val settled = payouts.batch(payer.maker(), batch.id(), "settle").expect(200)
                assertEquals("SETTLED", settled.text("status"))
                assertEquals("CONFIRMED", payout(payer, second.payoutId).text("status"))
                payouts.payout(payer.maker(), first.payoutId, "fail", REJECTED).refused(409, STATE)
                assertEquals(1, audited(payer, "payout_batch.download"))
            }

        @Test
        fun `a payout that fails gives the product its money back once`(): Unit =
            with(requests) {
                val (payer, bank, member) = setting()
                val owed = fixture.owe(payer, member, "loan-1")
                val batch = issued(payer, bank)
                val key = uuidV7()
                repeat(2) {
                    val failed =
                        payouts
                            .payout(payer.maker(), owed.payoutId, "fail", REJECTED, key)
                            .expect(200)
                    assertEquals("REJECTED", failed.text("failure_code"))
                }
                payouts.payout(payer.maker(), owed.payoutId, "fail", REJECTED).refused(409, STATE)

                assertBalances(payer, bank = "0", clearing = "0", owed = "0")
                assertEquals(listOf("loan-1"), returned(payer))
                assertEquals("SETTLED", batch(payer, batch).text("status"))
                assertEquals(1, audited(payer, "payout.fail"))
                get(payer.maker(), "$BATCHES/$batch/file").expect(404)
            }

        @Test
        fun `a product that cannot take its money back leaves the payout as it was`() =
            with(requests) {
                val (payer, bank, member) = setting()
                val owed = fixture.owe(payer, member, "loan-1")
                issued(payer, bank)
                source.refusing += payer.tenant.id
                try {
                    payouts.payout(payer.maker(), owed.payoutId, "fail", REJECTED).expect(500)
                } finally {
                    source.refusing -= payer.tenant.id
                }
                assertEquals("ISSUED", payout(payer, owed.payoutId).text("status"))
                assertBalances(payer, bank = "-1500.5", clearing = "0", owed = "1500.5")
                assertEquals(0, audited(payer, "payout.fail"))
            }

        @Test
        fun `a waiting payout is called off with a reason, and never paid`() =
            with(requests) {
                val (payer, bank, member) = setting()
                val owed = fixture.owe(payer, member, "loan-1")
                payouts
                    .payout(payer.checker(), owed.payoutId, "cancel", mapOf("reason" to " "))
                    .refused(422, "payments.reason_required")
                val reason = mapOf("reason" to "Loan withdrawn")
                val cancelled =
                    payouts.payout(payer.checker(), owed.payoutId, "cancel", reason).expect(200)
                assertEquals("CANCELLED", cancelled.text("status"))
                assertBalances(payer, bank = "0", clearing = "0", owed = "0")
                assertEquals(listOf("loan-1"), returned(payer))
                payouts.payout(payer.checker(), owed.payoutId, "cancel", reason).refused(409, STATE)
                payouts.prepare(payer, bank).refused(409, NOT_PAYABLE)
            }

        @Test
        fun `a product asks once for each reference, and the same again is the same payout`() {
            val (payer, _, member) = setting()
            val first = fixture.owe(payer, member, "loan-1")
            assertEquals(first, fixture.owe(payer, member, "loan-1"))
            assertEquals(1, stored(payer))
            assertEquals(1, journals(payer))
            // The ledger refuses the same key with another amount before payments is asked.
            assertFailsWith<RuntimeException> { fixture.owe(payer, member, "loan-1", "9") }
            assertEquals(1, stored(payer))
        }

        @Test
        fun `a payout goes the way its member prefers, else in cash, until staff choose`() =
            with(requests) {
                val (payer, bank, member) = setting()
                val other = fixture.member(payer, "M-0002")
                val preferred = fixture.owe(payer, member, "loan-1", channel = null)
                val cash = fixture.owe(payer, other, "loan-2", channel = null)
                assertEquals(PayoutChannel.BANK, preferred.channel)
                assertEquals(PayoutChannel.CASH, cash.channel)
                payouts.prepare(payer, bank, setOf(cash.payoutId)).refused(409, NOT_PAYABLE)

                val choice = mapOf("channel" to "BANK", "row_version" to 0)
                payouts.payout(payer.maker(), cash.payoutId, "channel", choice).expect(200)
                payouts
                    .payout(payer.maker(), cash.payoutId, "channel", choice)
                    .refused(409, "payments.payout_stale")
                // Its member has no account yet, so no file can name them.
                payouts.prepare(payer, bank, setOf(cash.payoutId)).refused(409, NOT_PAYABLE)
                val batch = payouts.prepare(payer, bank).expect(201)
                assertEquals("1", batch.text("payout_count"))
                payouts
                    .payout(payer.maker(), preferred.payoutId, "channel", choice)
                    .refused(409, STATE)
            }

        @Test
        fun `the preparer decides nothing, and what is refused or taken back waits again`() =
            with(requests) {
                val (payer, bank, member) = setting()
                val owed = fixture.owe(payer, member, "loan-1")
                val first = payouts.prepare(payer, bank).expect(201).id()
                payouts.batch(payer.maker(), first, "approve").refused(403, SELF)
                payouts.batch(payer.maker(), first, "reject", "No").refused(403, SELF)
                payouts
                    .batch(payer.checker(), first, "withdraw")
                    .refused(403, "payments.payout_batch_not_proposer")
                assertEquals(3, denied(payer))
                payouts.batch(payer.checker(), first, "reject", "Too early").expect(200)
                assertEquals("PENDING", payout(payer, owed.payoutId).text("status"))
                assertTrue(payout(payer, owed.payoutId).required("payout_batch_id").isNull)

                val second = payouts.prepare(payer, bank, setOf(owed.payoutId)).expect(201).id()
                payouts.batch(payer.maker(), second, "withdraw").expect(200)
                payouts.batch(payer.checker(), second, "approve").refused(409, BATCH_STATE)

                fixture.tills.payments.switchOff(
                    payer.tenant,
                    "require_maker_checker_for_payout_batches",
                )
                val third = payouts.prepare(payer, bank).expect(201).id()
                val approved = payouts.batch(payer.maker(), third, "approve").expect(200)
                assertEquals("true", approved.text("self_approved"))
            }

        @Test
        fun `an approved batch pays where the member was paid then, whatever changes after`() =
            with(requests) {
                val (payer, bank, member) = setting()
                fixture.owe(payer, member, "loan-1")
                val batch = payouts.prepare(payer, bank).expect(201).id()
                payouts.batch(payer.checker(), batch, "approve").expect(200)
                payouts.account(payer, member, "account" to "5555555555")
                issue(payer, batch)
                payouts.batch(payer.maker(), batch, "export").expect(200)
                assertTrue("0110234567" in file(payer.maker(), batch))
            }

        @Test
        fun `an account stays open while a batch out of it is unfinished`() =
            with(requests) {
                val (payer, bank, member) = setting()
                fixture.owe(payer, member, "loan-1")
                val batch = payouts.prepare(payer, bank).expect(201).id()
                val close = "${ApiPaths.SETTLEMENT_ACCOUNTS}/$bank/close"
                send(payer.checker(), close).refused(409, PAYING_OUT)
                payouts.batch(payer.checker(), batch, "approve").expect(200)
                send(payer.checker(), close).refused(409, PAYING_OUT)
                issue(payer, batch)
                payouts.batch(payer.maker(), batch, "export").expect(200)
                send(payer.checker(), close).refused(409, PAYING_OUT)
                payouts.batch(payer.maker(), batch, "settle").expect(200)
                assertEquals("CLOSED", send(payer.checker(), close).expect(200).text("status"))
            }

        @Test
        fun `a member whose account ended is not in an approved batch`() =
            with(requests) {
                val (payer, bank, member) = setting()
                val account = accounts(payer, member).single()
                val owed = fixture.owe(payer, member, "loan-1")
                val batch = payouts.prepare(payer, bank).expect(201).id()
                payouts.decide(payer.checker(), member, account, "end").expect(200)
                payouts
                    .batch(payer.checker(), batch, "approve")
                    .refused(409, "payments.payout_account_missing")
                assertEquals("PENDING", payout(payer, owed.payoutId).text("status"))
            }

        @Test
        fun `a batch needs an account that pays by file and a file that can hold the names`() =
            with(requests) {
                val payer = fixture.payer()
                val member = fixture.member(payer, "M-0001")
                payouts.account(payer, member, "holder_name" to "Łucja Żak")
                fixture.owe(payer, member, "loan-1")
                val bare = payouts.settlement(payer)
                payouts.prepare(payer, bare).refused(409, "payments.payout_profile_missing")
                payouts.prepare(payer, uuidV7()).expect(404)

                val (latin, bank, named) = setting(LATIN)
                payouts.account(latin, named, "holder_name" to "Łucja Żak")
                fixture.owe(latin, named, "loan-1")
                val batch = payouts.prepare(latin, bank).expect(201).id()
                payouts
                    .batch(latin.checker(), batch, "approve")
                    .refused(409, "payments.payout_file_not_encodable")
                assertEquals("PENDING", batch(latin, batch).text("status"))
            }

        @Test
        fun `a payout of another branch is posted in both, and given back in both`() =
            with(requests) {
                val (payer, bank) = setting()
                fixture.tills.linkBranches(payer.society)
                val away = fixture.tills.branch(payer.tenant, "PAY-2")
                val member = fixture.member(payer, "M-0002", away)
                payouts.account(payer, member)
                val owed = fixture.owe(payer, member, "loan-1", branch = away)
                issued(payer, bank)
                assertEquals(
                    mapOf<UUID?, Int>(payer.tenant.branch to 1, away to 2),
                    journalsByBranch(payer),
                )
                assertBalances(payer, bank = "-1500.5", clearing = "0", owed = "1500.5")
                payouts.payout(payer.maker(), owed.payoutId, "fail", REJECTED).expect(200)
                assertBalances(payer, bank = "0", clearing = "0", owed = "0")
            }

        @Test
        fun `payouts are read at their branch and batches by who sees every branch`() =
            with(requests) {
                val (payer, bank, member) = setting()
                val away = fixture.tills.branch(payer.tenant, "PAY-2")
                val other = fixture.member(payer, "M-0002", away)
                val here = fixture.owe(payer, member, "loan-1").payoutId
                val there = fixture.owe(payer, other, "loan-2", branch = away).payoutId
                val batch = payouts.prepare(payer, bank).expect(201).id()
                val local = Caller(payer.tenant.id, fixture.tills.payments.outsider())
                fixture.tills.payments.grant(
                    payer.tenant,
                    local.user,
                    PaymentPermissions.PAYOUT_PREPARE,
                    branch = away,
                )
                assertEquals(setOf(there), listed(local, ""))
                get(local, "$PAYOUTS/$here").expect(403)
                get(local, "$PAYOUTS?branch_id=${payer.tenant.branch}").expect(403)
                get(local, BATCHES).expect(403)
                get(local, "$BATCHES/$batch").expect(403)

                assertEquals(setOf(here, there), listed(payer.maker(), ""))
                mapOf(
                    "branch_id=$away" to there,
                    "member_id=$member" to here,
                    "payout_batch_id=$batch" to here,
                ).forEach { (filter, id) ->
                    assertEquals(setOf(id), listed(payer.maker(), "?$filter"), filter)
                }
                assertEquals(emptySet(), listed(payer.maker(), "?status=ISSUED"))
                assertEquals(emptySet(), listed(payer.maker(), "?channel=CHEQUE"))
                val waiting = get(payer.maker(), "$BATCHES?status=PENDING").expect(200)
                assertEquals(batch, waiting.required("items").single().id())

                val stranger = fixture.payer()
                get(stranger.maker(), "$PAYOUTS/$here").expect(404)
                get(stranger.maker(), "$BATCHES/$batch").expect(404)
                payouts.batch(stranger.checker(), batch, "approve").expect(404)
                assertEquals(emptySet(), listed(stranger.maker(), ""))
                payouts
                    .prepare(stranger, payouts.bank(stranger), listOf(here))
                    .refused(409, NOT_PAYABLE)
            }

        private fun setting(layout: Map<String, Any?> = PayoutRequests.LAYOUT): Setting {
            val payer = fixture.payer()
            val member = fixture.member(payer, "M-0001")
            payouts.account(payer, member)
            return Setting(payer, payouts.bank(payer, layout = layout), member)
        }

        /** Batches what waits, approves it and runs the job the approval asked for. */
        private fun issued(
            payer: Payer,
            bank: UUID,
        ): UUID =
            with(requests) {
                val id = payouts.prepare(payer, bank).expect(201).id()
                payouts.batch(payer.checker(), id, "approve").expect(200)
                issue(payer, id)
                id
            }

        private fun issue(
            payer: Payer,
            batch: UUID,
        ) = issuing.run(IssuePayoutBatchJobRequest(payer.tenant.id, batch))

        private fun payout(
            payer: Payer,
            id: UUID,
        ): JsonNode = with(requests) { get(payer.maker(), "$PAYOUTS/$id").expect(200) }

        private fun batch(
            payer: Payer,
            id: UUID,
        ): JsonNode = with(requests) { get(payer.maker(), "$BATCHES/$id").expect(200) }

        private fun file(
            caller: Caller,
            batch: UUID,
        ): String {
            val response = requests.get(caller, "$BATCHES/$batch/file").andReturn().response
            assertEquals(200, response.status)
            return response.contentAsByteArray.toString(Charsets.UTF_8)
        }

        private fun listed(
            caller: Caller,
            query: String,
        ): Set<UUID> =
            with(requests) {
                val page = get(caller, "$PAYOUTS$query").expect(200)
                page
                    .required("items")
                    .toList()
                    .map { it.id() }
                    .toSet()
            }

        private fun accounts(
            payer: Payer,
            member: UUID,
        ): List<UUID> =
            with(requests) {
                get(payer.maker(), accounts(member))
                    .expect(200)
                    .required("items")
                    .toList()
                    .map { it.id() }
            }

        private fun numbers(vararg tickets: PayoutTicket) = tickets.map { it.payoutNumber }

        private fun assertBalances(
            payer: Payer,
            bank: String,
            clearing: String,
            owed: String,
        ) = assertEquals(
            listOf(bank, clearing, owed).map(::BigDecimal),
            listOf(payer.bank, payer.clearing, payer.owed).map { fixture.balance(payer, it) },
        )

        private fun returned(payer: Payer): List<String> =
            source.returned
                .filter { it.organisationId == payer.tenant.id }
                .map { it.sourceReference }

        private fun stored(payer: Payer): Int =
            dsl.fetchCount(
                PAYOUT_INSTRUCTION,
                PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(payer.tenant.id),
            )

        private fun journals(payer: Payer): Int =
            dsl.fetchCount(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(payer.tenant.id))

        private fun journalsByBranch(payer: Payer): Map<UUID?, Int> =
            dsl
                .select(JOURNAL_LINE.BRANCH_ID, JOURNAL_LINE.JOURNAL_ENTRY_ID)
                .from(JOURNAL_LINE)
                .where(JOURNAL_LINE.ORGANISATION_ID.eq(payer.tenant.id))
                .fetchGroups(JOURNAL_LINE.BRANCH_ID, JOURNAL_LINE.JOURNAL_ENTRY_ID)
                .mapValues { (_, ids) -> ids.toSet().size }

        private fun audited(
            payer: Payer,
            action: String,
        ): Int =
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(payer.tenant.id)
                    .and(AUDIT_EVENT.ACTION.eq(action)),
            )

        private fun denied(payer: Payer): Int =
            dsl.fetchCount(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(payer.tenant.id)
                    .and(AUDIT_EVENT.OUTCOME.eq("DENIED"))
                    .and(AUDIT_EVENT.ACTION.startsWith("payout_batch.")),
            )

        private companion object {
            const val PAYING_OUT = "payments.settlement_account_paying_out"
            const val PAYOUTS = ApiPaths.PAYOUTS
            const val BATCHES = ApiPaths.PAYOUT_BATCHES
            const val STATE = "payments.payout_wrong_status"
            const val BATCH_STATE = "payments.payout_batch_wrong_status"
            const val NOT_PAYABLE = "payments.payout_not_payable"
            const val SELF = "payments.payout_batch_self_decision"
            val REJECTED = mapOf("failure_code" to "REJECTED")
            val LATIN = PayoutRequests.LAYOUT + ("encoding" to "WINDOWS_1252")
        }
    }

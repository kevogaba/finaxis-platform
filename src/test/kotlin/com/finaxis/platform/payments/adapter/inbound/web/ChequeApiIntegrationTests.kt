package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.ChequeFixture
import com.finaxis.platform.payments.ChequeFixture.Drawer
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.adapter.inbound.web.ChequeRequests.Accounts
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
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The cheques members pay with (#580), through their routes. */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class ChequeApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        dsl: DSLContext,
        context: ApplicationContext,
    ) {
        private val fixture = ChequeFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val cheques = ChequeRequests(requests, context)
        private val receipts = ReceiptRequests(requests)
        private val statements = StatementRequests(requests, context)

        private data class Setting(
            val at: Drawer,
            val accounts: Accounts,
            val member: UUID,
        )

        @Test
        fun `a cheque pays nothing until the bank has its money`(): Unit =
            with(requests) {
                val (at, accounts, member) = setting()
                fixture.receipts.owes(at.receiver, member, ObligationType.LOAN, "60")
                val cheque = cheques.receive(at, accounts, member).expect(201)
                assertEquals("RECEIVED", cheque.text("status"))
                assertTrue(ChequeRequests.DRAWER !in cheque.toString())
                assertEquals("UNCLEARED", receipt(at, cheque).required("receipt").text("status"))
                assertEquals(true, slip(at, cheque).required("uncleared").asBoolean())
                assertEquals("100", fixture.balance(at, at.waiting))
                assertEquals("0", fixture.balance(at, at.receiver.income))

                val cleared = cheques.act(at.maker(), cheque.id(), "clear").expect(200)
                assertEquals("CLEARED", cleared.text("status"))
                assertEquals("ALLOCATED", receipt(at, cheque).required("receipt").text("status"))
                assertEquals(false, slip(at, cheque).required("uncleared").asBoolean())
                assertEquals("0", fixture.balance(at, at.waiting))
                assertEquals("0", fixture.balance(at, at.transit))
                assertEquals("100", fixture.balance(at, at.payer.bank))
                assertEquals("0", fixture.balance(at, at.receiver.clearing))
                assertEquals("-60", fixture.balance(at, at.receiver.income))
                assertEquals("-40", fixture.balance(at, at.receiver.held))
                cheques.act(at.maker(), cheque.id(), "clear").refused(409, STATE)
                cheques.bounce(at.checker(), cheque.id()).refused(409, STATE)
            }

        @Test
        fun `a cheque that bounces is reversed whole, and the member owes the fee`(): Unit =
            with(requests) {
                val (at, accounts, member) = setting()
                fixture.receipts.owes(at.receiver, member, ObligationType.LOAN, "60")
                val cheque = cheques.receive(at, accounts, member).expect(201)
                cheques.bounce(at.checker(), cheque.id(), null).expect(400)
                val bounced = cheques.bounce(at.checker(), cheque.id()).expect(200)
                assertEquals("BOUNCED", bounced.text("status"))
                assertEquals("INSUFFICIENT_FUNDS", bounced.text("bounce_reason"))
                assertEquals("25.00", bounced.text("bounce_fee"))
                assertEquals("0.00", bounced.text("bounce_fee_paid"))
                assertEquals("BOUNCED", receipt(at, cheque).required("receipt").text("status"))
                assertEquals(true, slip(at, cheque).required("reversed").asBoolean())
                listOf(at.waiting, at.receiver.clearing, at.receiver.income, at.fees).forEach {
                    assertEquals("0", fixture.balance(at, it))
                }

                // The fee is paid like any other: before the loan, as the default order has it.
                val paid =
                    receipts
                        .record(at.receiver, accounts.bank, member, "30")
                        .expect(201)
                        .required("receipt")
                        .id()
                assertEquals("-25", fixture.balance(at, at.fees))
                assertEquals("25.00", read(at, cheque.id()).text("bounce_fee_paid"))

                // Undoing that payment makes the fee payable again.
                val undo = receipts.requestReversal(at.maker(), paid).expect(201).id()
                receipts.decide(at.checker(), undo, "approve").expect(200)
                assertEquals("0", fixture.balance(at, at.fees))
                assertEquals("0.00", read(at, cheque.id()).text("bounce_fee_paid"))
            }

        @Test
        fun `a cheque recorded in error, and one of a society without a fee, charges nothing`() {
            with(requests) {
                val (at, accounts, member) = setting()
                val wrong = cheques.receive(at, accounts, member).expect(201).id()
                val undone = cheques.bounce(at.checker(), wrong, "RECORDED_IN_ERROR").expect(200)
                assertTrue(undone.required("bounce_fee").isNull)

                val (free, theirs, payer) = setting(fee = null)
                val cheque = cheques.receive(free, theirs, payer).expect(201).id()
                val bounced = cheques.bounce(free.checker(), cheque).expect(200)
                assertTrue(bounced.required("bounce_fee").isNull)
            }
        }

        @Test
        fun `a repeat answers with the first cheque until that one bounced`(): Unit =
            with(requests) {
                val (at, accounts, member) = setting()
                val first = cheques.receive(at, accounts, member).expect(201).id()
                val again = cheques.receive(at, accounts, member, "cheque_number" to " 000 123")
                assertEquals(first, again.expect(201).id())
                cheques
                    .receive(at, accounts, member, "amount" to "101")
                    .refused(409, "payments.receipt_reference_conflict")
                assertEquals("100", fixture.balance(at, at.waiting))
                cheques.bounce(at.checker(), first).expect(200)
                val second = cheques.receive(at, accounts, member).expect(201).id()
                assertTrue(first != second)
                assertEquals("100", fixture.balance(at, at.waiting))
            }

        @Test
        fun `the bank's statement clears the cheque it shows`(): Unit =
            with(requests) {
                val (at, accounts, member) = setting()
                val cheque = cheques.receive(at, accounts, member).expect(201).id()
                val other =
                    cheques.receive(at, accounts, member, "cheque_number" to "9").expect(201)
                // Banks leave the leading zeros out.
                val import =
                    statements.import(
                        at.receiver,
                        accounts.bank,
                        line("123", "100.00"),
                        line("77", "5.00"),
                    )
                assertEquals(
                    mapOf("123" to "MATCHED", "77" to "CREATED_RECEIPT"),
                    statements.statuses(at.maker(), import),
                )
                assertEquals("CLEARED", read(at, cheque).text("status"))
                assertEquals("RECEIVED", read(at, other.id()).text("status"))
                assertEquals("105", fixture.balance(at, at.payer.bank))
                assertEquals("100", fixture.balance(at, at.waiting))
            }

        @Test
        fun `a line that may be either of two cheques books nothing until a person says which`() {
            with(requests) {
                val (at, accounts, member) = setting()
                val other = fixture.receipts.payouts.member(at.payer, "M-0002")
                val receipts =
                    listOf(member, other).map {
                        val cheque = cheques.receive(at, accounts, it).expect(201)
                        cheques.act(at.maker(), cheque.id(), "clear").expect(200)
                        cheque.text("receipt_id")
                    }
                val import =
                    statements.import(at.receiver, accounts.bank, line("123", "100.00"))
                assertEquals(
                    mapOf("123" to "UNMATCHED"),
                    statements.statuses(at.maker(), import),
                )
                assertEquals("200", fixture.balance(at, at.payer.bank))
                val exception =
                    statements
                        .exceptions(at.maker())
                        .single { it.text("reason") == "UNEXPLAINED_IN" }
                val record = mapOf("kind" to "RECEIPT", "record_id" to receipts.first())
                statements
                    .resolve(resolver(at), exception.id(), "MATCHED", "record" to record)
                    .expect(200)

                // Only the other one is left, so the next line is that one.
                val next = statements.import(at.receiver, accounts.bank, line("0123", "100.00"))
                assertEquals(
                    mapOf("0123" to "MATCHED"),
                    statements.statuses(at.maker(), next),
                )
                assertEquals("200", fixture.balance(at, at.payer.bank))
            }
        }

        @Test
        fun `cheques wait in an account that clears where every receipt does`() {
            val at = fixture.society()
            val member = fixture.receipts.payouts.member(at.payer, "M-0001")
            val elsewhere =
                fixture.receipts.set(
                    at.payer,
                    mapOf(
                        AccountRole.SETTLEMENT to at.waiting,
                        AccountRole.CLEARING to at.payer.bank,
                        AccountRole.TRANSIT to at.transit,
                    ),
                )
            val accounts = cheques.accounts(at.copy(waitingSet = elsewhere))
            with(requests) {
                cheques
                    .receive(at, accounts, member)
                    .refused(409, "payments.clearing_not_designated")
            }
            assertEquals("0", fixture.balance(at, at.waiting))
        }

        @Test
        fun `what a cheque needs is checked before anything is posted`(): Unit =
            with(requests) {
                val (at, accounts, member) = setting()
                val tomorrow =
                    API.format(
                        at.payer.society.today
                            .plusDays(1),
                    )
                listOf(
                    "amount" to "0" to "payments.amount_invalid",
                    "cheque_number" to "12-3" to "payments.cheque_number_invalid",
                    "bank_code" to " " to "payments.cheque_number_invalid",
                    "cheque_date" to tomorrow to "payments.cheque_date_invalid",
                    "drawer" to " " to "payments.cheque_drawer_invalid",
                    "clearing_account_id" to accounts.bank to "payments.cheque_account_invalid",
                    "bank_account_id" to accounts.waiting to "payments.cheque_account_invalid",
                ).forEach { (change, code) ->
                    cheques.receive(at, accounts, member, change).refused(422, code)
                }
                cheques.receive(at, accounts, member, "cheque_number" to null).expect(400)
                cheques.receive(at, accounts, uuidV7()).expect(404)
                cheques.receive(at, accounts, member, "bank_account_id" to uuidV7()).expect(404)
                assertEquals("0", fixture.balance(at, at.waiting))
            }

        @Test
        fun `the person who recorded a cheque does not bounce it`(): Unit =
            with(requests) {
                val (at, accounts, member) = setting()
                val cheque = cheques.receive(at, accounts, member).expect(201).id()
                cheques.bounce(at.maker(), cheque).expect(403)
                assertEquals("RECEIVED", read(at, cheque).text("status"))
            }

        @Test
        fun `cheques are listed for those who may read them, and the drawer is read alone`(): Unit =
            with(requests) {
                val (at, accounts, member) = setting()
                val cheque = cheques.receive(at, accounts, member).expect(201).id()
                val mine = listOf(cheque)
                assertEquals(mine, listed(at.maker(), "direction=IN"))
                assertEquals(emptyList(), listed(at.maker(), "direction=OUT"))
                assertEquals(emptyList(), listed(at.maker(), "direction=IN&status=CLEARED"))
                val narrow =
                    "direction=IN&status=RECEIVED&member_id=$member" +
                        "&settlement_account_id=${accounts.bank}&branch_id=${at.tenant.branch}"
                assertEquals(mine, listed(at.maker(), narrow))
                get(at.maker(), "${ApiPaths.CHEQUES}?direction=SIDEWAYS").expect(400)
                val page = get(at.maker(), "${ApiPaths.CHEQUES}?direction=IN").expect(200)
                assertTrue(ChequeRequests.DRAWER !in page.toString())
                val details = get(at.maker(), "${ApiPaths.CHEQUES}/$cheque").expect(200)
                assertEquals(ChequeRequests.DRAWER, details.text("drawer"))

                val payments = fixture.receipts.payouts.tills.payments
                val elsewhere = payments.outsider()
                payments.grant(
                    at.tenant,
                    elsewhere,
                    PaymentPermissions.RECEIPT_VIEW,
                    branch = at.receiver.otherBranch,
                )
                val reader = Caller(at.tenant.id, elsewhere, at.receiver.otherBranch)
                assertEquals(emptyList(), listed(reader, "direction=IN"))
                val here = "direction=IN&branch_id=${at.tenant.branch}"
                get(reader, "${ApiPaths.CHEQUES}?$here").expect(403)
                get(reader, "${ApiPaths.CHEQUES}?direction=OUT").expect(403)
                get(reader, "${ApiPaths.CHEQUES}/$cheque").expect(403)
                val stranger = Caller(at.tenant.id, payments.outsider())
                get(stranger, "${ApiPaths.CHEQUES}/$cheque").expect(403)
                get(at.maker(), "${ApiPaths.CHEQUES}/${uuidV7()}").expect(404)
            }

        private fun setting(fee: String? = "25.00"): Setting {
            val at = fixture.society(fee)
            val member = fixture.receipts.payouts.member(at.payer, "M-0001")
            return Setting(at, cheques.accounts(at), member)
        }

        private fun Drawer.maker() = payer.maker()

        private fun Drawer.checker() = payer.checker()

        /** Somebody who may settle exceptions and recorded nothing. */
        private fun resolver(at: Drawer): Caller {
            val people = fixture.receipts.payouts.tills.payments
            val person = people.outsider()
            people.grant(at.tenant, person, PaymentPermissions.RECONCILIATION_RESOLVE)
            return Caller(at.tenant.id, person, at.tenant.branch)
        }

        private fun read(
            at: Drawer,
            cheque: UUID,
        ): JsonNode =
            with(requests) {
                get(at.maker(), "${ApiPaths.CHEQUES}/$cheque").expect(200).required("cheque")
            }

        private fun receipt(
            at: Drawer,
            cheque: JsonNode,
        ): JsonNode =
            with(requests) {
                get(at.maker(), "${ApiPaths.RECEIPTS}/${cheque.text("receipt_id")}").expect(200)
            }

        private fun slip(
            at: Drawer,
            cheque: JsonNode,
        ): JsonNode =
            with(requests) {
                val path = "${ApiPaths.RECEIPTS}/${cheque.text("receipt_id")}/slip"
                get(at.maker(), path).expect(200)
            }

        private fun listed(
            caller: Caller,
            query: String,
        ): List<UUID> =
            with(requests) {
                get(caller, "${ApiPaths.CHEQUES}?$query")
                    .expect(200)
                    .required("items")
                    .toList()
                    .map { it.id() }
            }

        private companion object {
            const val STATE = "payments.cheque_state_invalid"
            val API: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
        }
    }

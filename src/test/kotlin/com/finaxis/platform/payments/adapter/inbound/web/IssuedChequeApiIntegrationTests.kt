package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.member.MemberExitFacts
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.payments.ChequeFixture
import com.finaxis.platform.payments.ChequeFixture.Drawer
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.adapter.inbound.web.ChequeRequests.Accounts
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import com.finaxis.platform.payments.application.payout.PayoutExitClearance
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.web.servlet.MockMvc
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The cheques the society draws for its payouts (#580), through their routes. */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class IssuedChequeApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        dsl: DSLContext,
        private val context: ApplicationContext,
    ) {
        private val fixture = ChequeFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val cheques = ChequeRequests(requests, context)
        private val payouts = PayoutRequests(requests)
        private val statements = StatementRequests(requests, context)

        private data class Setting(
            val at: Drawer,
            val accounts: Accounts,
            val member: UUID,
        )

        @Test
        fun `a drawn cheque leaves the bank in the books, and confirms the payout when paid`() {
            with(requests) {
                val (at, accounts, member) = setting()
                val payout = owe(at, member, "loan-1")
                cheques.draw(at, payout, accounts.bank).refused(409, "payments.payout_wrong_status")
                payouts.payout(at.payer.checker(), payout, "approve").expect(200)
                val cheque = cheques.draw(at, payout, accounts.bank).expect(201)
                assertEquals("ISSUED", cheque.text("status"))
                assertEquals("OUT", cheque.text("direction"))
                assertEquals("-40", fixture.balance(at, at.payer.bank))
                assertEquals("0", fixture.balance(at, at.payer.clearing))
                assertEquals("ISSUED", status(at, payout))
                assertTrue(PAYOUT_OPEN in blockers(at, member))
                payouts
                    .payout(at.payer.maker(), payout, "confirm", mapOf("external_reference" to "X"))
                    .expect(409)

                val paid = cheques.act(at.payer.maker(), cheque.id(), "present").expect(200)
                assertEquals("PRESENTED", paid.text("status"))
                assertEquals("CONFIRMED", status(at, payout))
                assertTrue(PAYOUT_OPEN !in blockers(at, member))
                cheques.act(at.payer.maker(), cheque.id(), "present").refused(409, STATE)
                cheques.act(at.payer.checker(), cheque.id(), "cancel").refused(409, STATE)
            }
        }

        @Test
        fun `a cancelled cheque gives the money back, and its number is used up`(): Unit =
            with(requests) {
                val (at, accounts, member) = setting()
                val payout = approved(at, member, "loan-1")
                val cheque = cheques.draw(at, payout, accounts.bank).expect(201).id()
                cheques.act(at.payer.maker(), cheque, "cancel").expect(403)
                val cancelled = cheques.act(at.payer.checker(), cheque, "cancel").expect(200)
                assertEquals("CANCELLED", cancelled.text("status"))
                assertEquals("FAILED", status(at, payout))
                assertEquals("0", fixture.balance(at, at.payer.bank))
                assertEquals("0", fixture.balance(at, at.payer.clearing))

                val next = approved(at, member, "loan-2")
                cheques
                    .draw(at, next, accounts.bank)
                    .refused(409, "payments.cheque_number_already_used")
                // The same leaf without the zeros a bank prints.
                cheques
                    .draw(at, next, accounts.bank, "456")
                    .refused(409, "payments.cheque_number_already_used")
                assertEquals("APPROVED", status(at, next))
                assertEquals("0", fixture.balance(at, at.payer.bank))
                cheques.draw(at, next, accounts.bank, "457").expect(201)
            }

        @Test
        fun `the bank's statement confirms the cheque it shows`(): Unit =
            with(requests) {
                val (at, accounts, member) = setting()
                val payout = approved(at, member, "loan-1")
                val cheque = cheques.draw(at, payout, accounts.bank).expect(201).id()
                val import =
                    statements.import(at.receiver, accounts.bank, line("456", "40.00", "DR"))
                assertEquals(
                    mapOf("456" to "MATCHED"),
                    statements.statuses(at.payer.maker(), import),
                )
                val read =
                    get(at.payer.maker(), "${ApiPaths.CHEQUES}/$cheque")
                        .expect(200)
                        .required("cheque")
                assertEquals("PRESENTED", read.text("status"))
                assertEquals("CONFIRMED", status(at, payout))
            }

        @Test
        fun `money that left is never said to be a cancelled cheque`(): Unit =
            with(requests) {
                val (at, accounts, member) = setting()
                val payout = approved(at, member, "loan-1")
                val cheque = cheques.draw(at, payout, accounts.bank).expect(201).id()
                cheques.act(at.payer.checker(), cheque, "cancel").expect(200)
                statements.import(at.receiver, accounts.bank, line("456", "40.00", "DR"))
                val exception =
                    statements
                        .exceptions(at.payer.maker())
                        .single { it.text("reason") == "UNEXPLAINED_OUT" }
                val people = fixture.receipts.payouts.tills.payments
                val person = people.outsider()
                people.grant(at.tenant, person, PaymentPermissions.RECONCILIATION_RESOLVE)
                val record = mapOf("kind" to "PAYOUT", "record_id" to payout)
                statements
                    .resolve(
                        Caller(at.tenant.id, person, at.tenant.branch),
                        exception.id(),
                        "MATCHED",
                        "record" to record,
                    ).refused(422, "payments.reconciliation_record_unknown")
            }

        @Test
        fun `a cheque is drawn on a bank account, for a payout that asks for one`(): Unit =
            with(requests) {
                val (at, accounts, member) = setting()
                val payout = approved(at, member, "loan-1")
                cheques
                    .draw(at, payout, accounts.waiting)
                    .refused(422, "payments.cheque_account_invalid")
                cheques
                    .draw(at, payout, accounts.bank, "4-5")
                    .refused(422, "payments.cheque_number_invalid")
                cheques.draw(at, payout, uuidV7()).expect(404)
                cheques.draw(at, uuidV7(), accounts.bank).expect(404)
                val cash =
                    fixture.receipts.payouts
                        .owe(at.payer, member, "loan-2", "40", PayoutChannel.CASH)
                        .payoutId
                payouts.payout(at.payer.checker(), cash, "approve").expect(200)
                cheques.draw(at, cash, accounts.bank).refused(409, "payments.payout_wrong_status")
                assertEquals("0", fixture.balance(at, at.payer.bank))
            }

        private fun setting(): Setting {
            val at = fixture.society()
            val member = fixture.receipts.payouts.member(at.payer, "M-0001")
            return Setting(at, cheques.accounts(at), member)
        }

        private fun owe(
            at: Drawer,
            member: UUID,
            reference: String,
        ): UUID =
            fixture.receipts.payouts
                .owe(at.payer, member, reference, "40", PayoutChannel.CHEQUE)
                .payoutId

        private fun approved(
            at: Drawer,
            member: UUID,
            reference: String,
        ): UUID =
            with(requests) {
                val payout = owe(at, member, reference)
                payouts.payout(at.payer.checker(), payout, "approve").expect(200)
                payout
            }

        private fun status(
            at: Drawer,
            payout: UUID,
        ): String =
            with(requests) {
                val read = get(at.payer.maker(), "${ApiPaths.PAYOUTS}/$payout").expect(200)
                (read.get("payout") ?: read).text("status")
            }

        private fun blockers(
            at: Drawer,
            member: UUID,
        ): Set<String> =
            context.getBean(PayoutExitClearance::class.java).blockers(
                MemberExitFacts(
                    organisationId = at.tenant.id,
                    memberId = member,
                    exitId = uuidV7(),
                    homeBranchId = at.tenant.branch,
                    kind = MemberExitKind.VOLUNTARY,
                    effectiveOn = at.payer.society.today,
                    noticeGivenOn = at.payer.society.today,
                ),
            )

        private companion object {
            const val STATE = "payments.cheque_state_invalid"
            const val PAYOUT_OPEN = "payout_open"
        }
    }

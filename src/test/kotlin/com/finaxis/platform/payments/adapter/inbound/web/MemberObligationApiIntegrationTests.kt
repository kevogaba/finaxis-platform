package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.payments.PayoutSourceTestConfiguration
import com.finaxis.platform.payments.ReceiptFixture
import com.finaxis.platform.payments.ReceiptFixture.Receiver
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
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a member can pay, before a receipt is recorded, and a receipt found by its number. */
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PayoutSourceTestConfiguration::class,
)
@SpringBootTest
@AutoConfigureMockMvc
class MemberObligationApiIntegrationTests
    @Autowired
    constructor(
        mockMvc: MockMvc,
        codec: ApiJsonCodec,
        private val dsl: DSLContext,
        context: ApplicationContext,
    ) {
        private val fixture = ReceiptFixture(context, dsl)
        private val requests = PaymentRequests(mockMvc, codec)
        private val receipts = ReceiptRequests(requests)

        @Test
        fun `an amount is split as the receipt would split it, and nothing is recorded`() {
            val at = fixture.receiver()
            val member = fixture.payouts.member(at.payer, "M-0001")
            fixture.owes(at, member, ObligationType.DEPOSIT, "300")
            fixture.owes(at, member, ObligationType.LOAN, "500")
            with(requests) {
                val asked =
                    get(at.payer.maker(), "${obligations(member)}?amount=1000").expect(200)
                assertEquals(
                    listOf("LOAN LOAN-1 500.00", "DEPOSIT DEPOSIT-1 300.00"),
                    asked.required("obligations").toList().map {
                        "${it.text("type")} ${it.text("reference")} ${it.text("due")}"
                    },
                )
                val plan = asked.required("plan")
                assertEquals(listOf("LOAN 500.00", "DEPOSIT 300.00"), plan.amounts())
                assertEquals("200.00", plan.text("held"))
                assertEquals(0, stored(at))

                val bank = receipts.bank(at)
                val recorded = receipts.record(at, bank, member, "1000").expect(201)
                assertEquals(plan.amounts() + "HELD 200.00", recorded.amounts())
            }
        }

        @Test
        fun `without an amount only what is open is answered`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                val member = fixture.payouts.member(at.payer, "M-0001")
                val answer = get(at.payer.maker(), obligations(member)).expect(200)
                assertTrue(answer.required("plan").isNull)
                assertEquals(0, answer.required("obligations").size())
            }

        @Test
        fun `an amount that is none, an unknown member and one who left are refused`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                val member = fixture.payouts.member(at.payer, "M-0001")
                val path = obligations(member)
                get(at.payer.maker(), "$path?amount=ten").refused(400, "invalid_parameter")
                get(at.payer.maker(), "$path?amount=0").refused(422, "payments.amount_invalid")
                get(at.payer.maker(), "$path?amount=1.001").refused(422, "payments.amount_invalid")
                get(at.payer.maker(), obligations(uuidV7())).expect(404)
                dsl
                    .update(MEMBER)
                    .set(MEMBER.STATUS, "EXITED")
                    .set(MEMBER.ADMITTED_ON, at.payer.society.today)
                    .set(MEMBER.EXITED_ON, at.payer.society.today)
                    .where(MEMBER.ID.eq(member))
                    .execute()
                get(at.payer.maker(), path).refused(409, "payments.receipt_member_left")
            }

        @Test
        fun `reading receipts is not enough to ask what a member owes`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                val member = fixture.payouts.member(at.payer, "M-0001")
                val reader = holder(at, PaymentPermissions.RECEIPT_VIEW)
                get(reader, obligations(member)).refused(403, "forbidden")
                val teller = holder(at, PaymentPermissions.RECEIPT_RECORD)
                get(teller, obligations(member)).expect(200)
            }

        @Test
        fun `a receipt is found by its whole number`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                val member = fixture.payouts.member(at.payer, "M-0001")
                val bank = receipts.bank(at)
                receipts.record(at, bank, member, "10").expect(201)
                receipts.record(at, bank, member, "20", "reference" to "FT2").expect(201)
                val list = "${ApiPaths.RECEIPTS}?receipt_number="
                val found = get(at.payer.checker(), "${list}r00000002").expect(200)
                assertEquals(
                    listOf("20.00"),
                    found.required("items").toList().map { it.text("amount") },
                )
                val none = get(at.payer.checker(), "${list}R0000000").expect(200)
                assertEquals(0, none.required("items").size())
            }

        @Test
        fun `a payout is found by its whole number`(): Unit =
            with(requests) {
                val at = fixture.receiver()
                val member = fixture.payouts.member(at.payer, "M-0001")
                receipts.record(at, receipts.bank(at), member, "100").expect(201)
                val payout =
                    receipts.useHeld(at.payer.maker(), member, "payouts", "40").expect(201)
                val list = "${ApiPaths.PAYOUTS}?payout_number="
                val number = payout.text("payout_number")
                val found = get(at.payer.maker(), "$list${number.lowercase()}").expect(200)
                assertEquals(payout.id(), found.required("items").single().id())
                val none = get(at.payer.maker(), "${list}P99999999").expect(200)
                assertEquals(0, none.required("items").size())
            }

        private fun holder(
            at: Receiver,
            code: String,
        ): Caller {
            val people = fixture.payouts.tills.payments
            val person = people.outsider()
            people.grant(at.tenant, person, code)
            return Caller(at.tenant.id, person, at.tenant.branch)
        }

        private fun stored(at: Receiver): Int =
            dsl.fetchCount(RECEIPT, RECEIPT.ORGANISATION_ID.eq(at.tenant.id))

        private fun JsonNode.amounts(): List<String> =
            required("parts").toList().map { "${it.text("type")} ${it.text("amount")}" }

        private fun obligations(member: UUID): String = "${ApiPaths.MEMBERS}/$member/obligations"
    }

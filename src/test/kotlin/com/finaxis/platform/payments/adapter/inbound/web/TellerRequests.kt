package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.PayoutFixture.Payer
import com.finaxis.platform.payments.ReceiptFixture
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import org.springframework.test.web.servlet.ResultActionsDsl
import java.util.UUID

/** The routes of a teller, who is the checker of a [Receiver] at the till it holds (#578). */
internal class TellerRequests(
    private val requests: PaymentRequests,
    private val fixture: ReceiptFixture,
) {
    private val payouts = PayoutRequests(requests)

    /** Opens the till of [receiver] for its checker; the session. */
    fun open(receiver: Receiver): UUID =
        with(receiver.payer.society) {
            fixture.payouts.tills
                .open(this, till, tenant.checker)
                .id
        }

    /** The teller takes [amount] from [member] under the slip `S1`; [changes] replace fields. */
    @Suppress("LongParameterList") // The facts of one receipt, most of them the same each time.
    fun take(
        receiver: Receiver,
        session: UUID,
        member: UUID,
        amount: String,
        vararg changes: Pair<String, Any?>,
        key: UUID = uuidV7(),
    ): ResultActionsDsl =
        requests.send(
            receiver.payer.checker(),
            "${ApiPaths.TILL_SESSIONS}/$session/receipts",
            mapOf<String, Any?>(
                "member_id" to member,
                "amount" to amount,
                "reference" to "S1",
            ) + changes,
            key = key,
        )

    /** The teller pays [payout] in cash. */
    fun pay(
        receiver: Receiver,
        session: UUID,
        payout: UUID,
        approval: UUID? = null,
        key: UUID = uuidV7(),
    ): ResultActionsDsl =
        requests.send(
            receiver.payer.checker(),
            "${ApiPaths.TILL_SESSIONS}/$session/payouts",
            mapOf("payout_id" to payout, "teller_approval_id" to approval),
            key = key,
        )

    /** The teller asks for what [request] states. */
    fun ask(
        receiver: Receiver,
        session: UUID,
        vararg request: Pair<String, Any?>,
    ): ResultActionsDsl =
        requests.send(
            receiver.payer.checker(),
            "${ApiPaths.TILL_SESSIONS}/$session/teller-approvals",
            mapOf(*request),
        )

    /** Has [caller] do [verb] to the approval [id]. */
    fun decide(
        caller: Caller,
        id: UUID,
        verb: String,
        reason: String? = null,
    ): ResultActionsDsl =
        requests.send(
            caller,
            "${ApiPaths.TELLER_APPROVALS}/$id/$verb",
            reason?.let { mapOf("reason" to it) },
        )

    /** A payout of [amount] to [member] in cash, approved. */
    fun payout(
        payer: Payer,
        member: UUID,
        amount: String,
        reference: String = "loan-1",
    ): UUID =
        with(requests) {
            fixture.payouts.owe(payer, member, reference, amount, PayoutChannel.CASH)
            val id =
                get(payer.maker(), "${ApiPaths.PAYOUTS}?status=PENDING")
                    .expect(200)
                    .required("items")
                    .single { it.text("source_reference") == reference }
                    .id()
            payouts.payout(payer.checker(), id, "approve").expect(200)
            id
        }
}

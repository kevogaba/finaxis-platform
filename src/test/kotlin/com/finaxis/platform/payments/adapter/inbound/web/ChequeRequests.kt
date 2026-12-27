package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.ChequeFixture.Drawer
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import org.springframework.context.ApplicationContext
import org.springframework.test.web.servlet.ResultActionsDsl
import java.time.format.DateTimeFormatter
import java.util.UUID

/** The cheque routes as the two people of a [Drawer] call them (#580). */
internal class ChequeRequests(
    private val requests: PaymentRequests,
    context: ApplicationContext,
) {
    private val payouts = PayoutRequests(requests)
    private val statements = StatementRequests(requests, context)

    /** The two accounts of a cheque a member pays with. */
    data class Accounts(
        val waiting: UUID,
        val bank: UUID,
    )

    /** Gives [at] an account where cheques wait and a bank account whose statements are read. */
    fun accounts(at: Drawer): Accounts =
        Accounts(
            waiting =
                payouts.settlement(
                    at.payer,
                    "code" to "CHEQUES",
                    "name" to "Cheques in hand",
                    "kind" to "CHEQUE_CLEARING",
                    "mapping_set_id" to at.waitingSet,
                ),
            bank = statements.bank(at.receiver, "mapping_set_id" to at.bankSet),
        )

    /** The maker records a cheque of 100 of [member]; [changes] replace its fields. */
    fun receive(
        at: Drawer,
        accounts: Accounts,
        member: UUID,
        vararg changes: Pair<String, Any?>,
        key: UUID = uuidV7(),
    ): ResultActionsDsl =
        requests.send(
            at.payer.maker(),
            ApiPaths.CHEQUES,
            mapOf<String, Any?>(
                "clearing_account_id" to accounts.waiting,
                "bank_account_id" to accounts.bank,
                "member_id" to member,
                "amount" to "100",
                "cheque_number" to "000123",
                "bank_code" to "01100",
                "cheque_date" to API.format(at.payer.society.today),
                "drawer" to DRAWER,
            ) + changes,
            key = key,
        )

    /** Has [caller] do [verb] to the cheque [id]. */
    fun act(
        caller: Caller,
        id: UUID,
        verb: String,
        body: Map<String, Any?>? = null,
    ): ResultActionsDsl = requests.send(caller, "${ApiPaths.CHEQUES}/$id/$verb", body)

    /** Has [caller] record that the cheque [id] came back for [reason]. */
    fun bounce(
        caller: Caller,
        id: UUID,
        reason: String? = "INSUFFICIENT_FUNDS",
    ): ResultActionsDsl = act(caller, id, "bounce", mapOf("reason" to reason))

    /** The maker draws the cheque [number] of [account] for the approved payout [payout]. */
    fun draw(
        at: Drawer,
        payout: UUID,
        account: UUID,
        number: String = "000456",
    ): ResultActionsDsl =
        payouts.payout(
            at.payer.maker(),
            payout,
            "cheque",
            mapOf("settlement_account_id" to account, "cheque_number" to number),
        )

    companion object {
        /** Who drew the cheque of [receive]. */
        const val DRAWER = "Juma Drawer"
        private val API: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy")
    }
}

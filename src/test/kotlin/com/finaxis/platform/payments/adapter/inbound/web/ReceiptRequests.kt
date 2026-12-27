package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import org.springframework.test.web.servlet.ResultActionsDsl
import java.util.UUID

/** The receipt routes as the two people of a [Receiver] call them (#573). */
internal class ReceiptRequests(
    private val requests: PaymentRequests,
) {
    private val payouts = PayoutRequests(requests)

    /** Gives [receiver] an approved bank account that takes money; its id. */
    fun bank(
        receiver: Receiver,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        payouts.settlement(
            receiver.payer,
            "mapping_set_id" to receiver.mappingSet,
            *changes,
        )

    /** Records [amount] of [member] (null: not known); [changes] replace its fields. */
    @Suppress("LongParameterList") // A test states what differs from the defaults.
    fun record(
        receiver: Receiver,
        account: UUID,
        member: UUID?,
        amount: String,
        vararg changes: Pair<String, Any?>,
        key: UUID = uuidV7(),
    ): ResultActionsDsl =
        requests.send(
            receiver.payer.maker(),
            ApiPaths.RECEIPTS,
            mapOf<String, Any?>(
                "settlement_account_id" to account,
                "member_id" to member,
                "amount" to amount,
                "reference" to "FT1",
            ) + changes,
            key = key,
        )

    /** Asks, as [caller], for the receipt [id] to be undone. */
    fun requestReversal(
        caller: Caller,
        id: UUID,
        reason: String? = "Wrong member",
    ): ResultActionsDsl =
        requests.send(
            caller,
            "${ApiPaths.RECEIPTS}/$id/reversals",
            mapOf("reason" to reason),
        )

    /** Has [caller] do [verb] to the request [id]. */
    fun decide(
        caller: Caller,
        id: UUID,
        verb: String,
        reason: String? = null,
    ): ResultActionsDsl =
        requests.send(
            caller,
            "${ApiPaths.RECEIPT_REVERSALS}/$id/$verb",
            reason?.let { mapOf("reason" to it) },
        )

    /** Has the maker record [amount] that nobody recognises; the id of its item in suspense. */
    fun unknown(
        receiver: Receiver,
        account: UUID,
        amount: String,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        with(requests) {
            val receipt =
                record(receiver, account, null, amount, *changes)
                    .expect(201)
                    .required("receipt")
                    .text("id")
            get(receiver.payer.maker(), "${ApiPaths.SUSPENSE_ITEMS}?status=OPEN")
                .expect(200)
                .required("items")
                .single { it.text("receipt_id") == receipt }
                .id()
        }

    /** Has [caller] say that the money of [item] is [member]'s; [changes] replace the fields. */
    fun resolve(
        caller: Caller,
        item: UUID,
        member: UUID?,
        vararg changes: Pair<String, Any?>,
    ): ResultActionsDsl =
        requests.send(
            caller,
            "${ApiPaths.SUSPENSE_ITEMS}/$item/resolutions",
            mapOf<String, Any?>(
                "kind" to "IDENTIFY",
                "member_id" to member,
                "reason" to "They showed the slip",
            ) + changes,
        )

    /** Has [caller] do [verb] to what was said of an item. */
    fun decideSuspense(
        caller: Caller,
        id: UUID,
        verb: String,
        reason: String? = null,
    ): ResultActionsDsl =
        requests.send(
            caller,
            "${ApiPaths.SUSPENSE_RESOLUTIONS}/$id/$verb",
            reason?.let { mapOf("reason" to it) },
        )

    /** Has [caller] use [amount] of what is held for [member]: `applications` or `payouts`. */
    fun useHeld(
        caller: Caller,
        member: UUID,
        verb: String,
        amount: String,
        vararg changes: Pair<String, Any?>,
    ): ResultActionsDsl =
        requests.send(
            caller,
            "${heldMoney(member)}/$verb",
            mapOf<String, Any?>(
                "branch_id" to caller.branch,
                "amount" to amount,
                "reference" to "held-1",
            ) + changes,
        )
}

/** Where what is held for [member] is read. */
internal fun heldMoney(member: UUID): String = "${ApiPaths.MEMBERS}/$member/held-money"

/** A stated split of [parts], each a type, a reference and an amount, and [held]. */
internal fun split(
    vararg parts: Triple<String, String, String>,
    held: String? = null,
): Map<String, Any?> =
    mapOf(
        "parts" to
            parts.map { (type, reference, amount) ->
                mapOf("type" to type, "reference" to reference, "amount" to amount)
            },
        "held" to held,
    )

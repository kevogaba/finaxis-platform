package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.PayoutFixture.Payer
import com.finaxis.platform.payments.adapter.inbound.web.PaymentRequests.Caller
import org.springframework.test.web.servlet.ResultActionsDsl
import java.util.UUID

/** The payout routes as the two people of a [Payer] call them (#572). */
internal class PayoutRequests(
    private val requests: PaymentRequests,
) {
    /** Proposes [account] for [member]; [changes] replace its fields. */
    fun propose(
        payer: Payer,
        member: UUID,
        vararg changes: Pair<String, Any?>,
    ): ResultActionsDsl = requests.send(payer.maker(), accounts(member), BANK_DETAILS + changes)

    /** Has [caller] do [verb] to the payout account [id] of [member]. */
    fun decide(
        caller: Caller,
        member: UUID,
        id: UUID,
        verb: String,
        reason: String? = null,
    ): ResultActionsDsl =
        requests.send(
            caller,
            "${accounts(member)}/$id/$verb",
            reason?.let { mapOf("reason" to it) },
        )

    /** Gives [member] an approved account; its id. */
    fun account(
        payer: Payer,
        member: UUID,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        with(requests) {
            val id = propose(payer, member, *changes).expect(201).id()
            decide(payer.checker(), member, id, "approve").expect(200)
            id
        }

    /** Gives [payer] an approved bank account that pays by file; its id. */
    fun bank(
        payer: Payer,
        branch: UUID = payer.tenant.branch,
        layout: Map<String, Any?> = LAYOUT,
    ): UUID =
        settlement(payer, "payout_profile_id" to fileProfile(payer, layout), "branch_id" to branch)

    /** Gives [payer] the profile of a bulk payment file; its id. */
    fun fileProfile(
        payer: Payer,
        layout: Map<String, Any?> = LAYOUT,
    ): UUID =
        with(requests) {
            val profile =
                mapOf(
                    "code" to "BULK",
                    "name" to "Bulk payments",
                    "kind" to "PAYOUT_BATCH",
                    "format" to "CSV",
                    "layout" to layout,
                )
            send(payer.maker(), ApiPaths.PAYMENT_FILE_PROFILES, profile).expect(201).id()
        }

    /** Gives [payer] an approved settlement account with [changes]; its id. */
    fun settlement(
        payer: Payer,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        with(requests) {
            val body =
                mapOf(
                    "code" to "MAIN",
                    "name" to "Main account",
                    "kind" to "BANK",
                    "branch_id" to payer.tenant.branch,
                    "mapping_set_id" to payer.mappingSet,
                )
            val id =
                send(payer.maker(), ApiPaths.SETTLEMENT_ACCOUNTS, body + changes).expect(201).id()
            send(payer.checker(), "${ApiPaths.SETTLEMENT_ACCOUNTS}/$id/approve").expect(200)
            id
        }

    /** Batches [payouts], or what waits, out of [account]. */
    fun prepare(
        payer: Payer,
        account: UUID,
        payouts: Collection<UUID>? = null,
    ): ResultActionsDsl =
        requests.send(
            payer.maker(),
            ApiPaths.PAYOUT_BATCHES,
            mapOf("settlement_account_id" to account, "payout_ids" to payouts),
        )

    /** Has [caller] do [verb] to the batch [id]. */
    fun batch(
        caller: Caller,
        id: UUID,
        verb: String,
        reason: String? = null,
    ): ResultActionsDsl =
        requests.send(
            caller,
            "${ApiPaths.PAYOUT_BATCHES}/$id/$verb",
            reason?.let { mapOf("reason" to it) },
        )

    /** Has [caller] do [verb] to the payout [id] with [body]. */
    fun payout(
        caller: Caller,
        id: UUID,
        verb: String,
        body: Map<String, Any?> = emptyMap(),
        key: UUID = uuidV7(),
    ): ResultActionsDsl = requests.send(caller, "${ApiPaths.PAYOUTS}/$id/$verb", body, key = key)

    companion object {
        /** The bank details of [propose]. */
        val BANK_DETAILS: Map<String, Any?> =
            mapOf(
                "channel" to "BANK",
                "holder_name" to "Asha Mwangi",
                "account" to "0110234567",
                "bank_code" to "01",
                "branch_code" to "094",
            )

        /** A file of name, account, amount and reference, without a header line. */
        val LAYOUT: Map<String, Any?> =
            mapOf(
                "columns" to
                    listOf("BENEFICIARY_NAME", "ACCOUNT", "AMOUNT", "REFERENCE")
                        .map { mapOf("meaning" to it) },
                "has_header" to false,
            )
    }
}

/** Where the payout accounts of [member] are. */
internal fun accounts(member: UUID): String = "${ApiPaths.MEMBERS}/$member/payout-accounts"

/** The person who prepares. */
internal fun Payer.maker() = Caller(tenant.id, tenant.maker, tenant.branch)

/** The person who approves. */
internal fun Payer.checker() = Caller(tenant.id, tenant.checker, tenant.branch)

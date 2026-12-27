package com.finaxis.platform.payments

import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.roleLeg
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.jooq.tables.references.BYLAW_PARAMETER
import com.finaxis.platform.jooq.tables.references.BYLAW_POLICY_VERSION
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import org.jooq.DSLContext
import org.jooq.JSONB
import org.springframework.context.ApplicationContext
import java.time.OffsetDateTime
import java.util.UUID

/**
 * A society that takes and draws cheques (#580): what [ReceiptFixture] gives, with an account
 * where cheques wait, one for money on its way, the rules of a cheque that clears, and a fee for
 * one that bounces.
 */
internal class ChequeFixture(
    context: ApplicationContext,
    private val dsl: DSLContext,
) {
    /** The society behind it, its books, people, receipts and payouts. */
    val receipts = ReceiptFixture(context, dsl)
    private val schema = JournalSchemaFixture(dsl)

    /** The society and its accounts for cheques. */
    data class Drawer(
        val receiver: Receiver,
        /** The ledger account of cheques that wait. */
        val waiting: UUID,
        val transit: UUID,
        val fees: UUID,
        /** The approved sets of the account where cheques wait and of the bank account. */
        val waitingSet: UUID,
        val bankSet: UUID,
    ) {
        /** The tenant and its two people. */
        val tenant get() = receiver.tenant

        /** The society as its payouts see it. */
        val payer get() = receiver.payer
    }

    /** A new society whose by-laws charge [fee] for a cheque that bounces, or nothing. */
    fun society(fee: String? = "25.00"): Drawer {
        val receiver = receipts.receiver()
        val tenant = receiver.tenant
        val waiting = schema.insertAccount(tenant.id, "1030", "ASSET")
        val transit = schema.insertAccount(tenant.id, "1950", "ASSET")
        val fees = schema.insertAccount(tenant.id, "4010", "INCOME")
        val payer = receiver.payer
        val own =
            mapOf(
                AccountRole.CASH to payer.society.cash,
                AccountRole.CLEARING to receiver.clearing,
                AccountRole.MEMBER_PAYABLE to receiver.held,
                AccountRole.PAYOUTS_CLEARING to payer.clearing,
                AccountRole.SUSPENSE to receiver.suspense,
                AccountRole.FEES to fees,
            )
        val tenantSet = receipts.set(payer, own)
        receipts.payouts.tills.payments
            .store(tenant, "payments_mapping_set_id", tenantSet.toString())
        fee?.let { charge(tenant.id, it) }
        approveRules(receiver)
        return Drawer(
            receiver = receiver,
            waiting = waiting,
            transit = transit,
            fees = fees,
            waitingSet = receipts.set(payer, rolesOf(receiver, waiting, transit)),
            bankSet = receipts.set(payer, rolesOf(receiver, payer.bank, transit)),
        )
    }

    /** What [account] holds, debits less credits, as text. */
    fun balance(
        at: Drawer,
        account: UUID,
    ): String = receipts.payouts.balance(at.payer, account).toPlainString()

    private fun rolesOf(
        receiver: Receiver,
        ledger: UUID,
        transit: UUID,
    ): Map<AccountRole, UUID> =
        mapOf(
            AccountRole.SETTLEMENT to ledger,
            AccountRole.CLEARING to receiver.clearing,
            AccountRole.PAYOUTS_CLEARING to receiver.payer.clearing,
            AccountRole.SUSPENSE to receiver.suspense,
            AccountRole.TRANSIT to transit,
        )

    private fun charge(
        organisation: UUID,
        fee: String,
    ) {
        val version =
            dsl
                .selectFrom(BYLAW_POLICY_VERSION)
                .where(BYLAW_POLICY_VERSION.ORGANISATION_ID.eq(organisation))
                .fetchSingle()
                .id!!
        dsl
            .insertInto(BYLAW_PARAMETER)
            .set(BYLAW_PARAMETER.ORGANISATION_ID, organisation)
            .set(BYLAW_PARAMETER.POLICY_VERSION_ID, version)
            .set(BYLAW_PARAMETER.PARAMETER_KEY, "cheque_bounce_fee")
            .set(BYLAW_PARAMETER.VALUE, JSONB.jsonb("""{"amount": "$fee", "currency": "KES"}"""))
            .set(BYLAW_PARAMETER.CREATED_AT, OffsetDateTime.now())
            .execute()
    }

    private fun approveRules(receiver: Receiver) {
        val transit = AccountRole.TRANSIT
        val settlement = AccountRole.SETTLEMENT
        rule(receiver, "TRANSFER_SENT", transit to "TRANSIT_IN", settlement to "MONEY_SENT")
        rule(
            receiver,
            "TRANSFER_RECEIVED",
            settlement to "MONEY_RECEIVED",
            transit to "TRANSIT_OUT",
        )
        rule(
            receiver,
            "CHEQUE_BOUNCE_FEE",
            AccountRole.CLEARING to "FEE",
            AccountRole.FEES to "FEE",
        )
    }

    private fun rule(
        receiver: Receiver,
        event: String,
        debit: Pair<AccountRole, String>,
        credit: Pair<AccountRole, String>,
    ) = receipts.payouts.tills.approveRule(
        receiver.tenant,
        receiver.payer.society.today,
        event,
        listOf(
            roleLeg(1, PostingSide.DEBIT, debit.first).copy(amountSource = debit.second),
            roleLeg(2, PostingSide.CREDIT, credit.first).copy(amountSource = credit.second),
        ),
    )
}

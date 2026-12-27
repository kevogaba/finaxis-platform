package com.finaxis.platform.payments

import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.approvedMappingSet
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.roleLeg
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.payments.Obligation
import com.finaxis.platform.common.payments.ObligationProvider
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.jooq.tables.references.BYLAW_POLICY_VERSION
import com.finaxis.platform.payments.PayoutFixture.Payer
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * A society that takes its members' money (#573): what [PayoutFixture] gives, with by-laws, the
 * receipts clearing account, an account for held money, the rules of receipts, and two products
 * ([LedgerObligationProvider]) that a member can pay.
 */
internal class ReceiptFixture(
    private val context: ApplicationContext,
    private val dsl: DSLContext,
) {
    /** The society behind it, its books, people and payouts. */
    val payouts = PayoutFixture(context, dsl)
    private val schema = JournalSchemaFixture(dsl)

    /** The society and its accounts for receipts. */
    data class Receiver(
        val payer: Payer,
        val clearing: UUID,
        val held: UUID,
        /** Where both products put what they take. */
        val income: UUID,
        /** Where money waits that nobody recognises (#577). */
        val suspense: UUID,
        /** The approved set of its settlement account. */
        val mappingSet: UUID,
        /** A second active branch, linked to the first. */
        val otherBranch: UUID,
    ) {
        /** The tenant and its two people. */
        val tenant get() = payer.tenant
    }

    /** A new society, or that of [payer], which may have its [bylaws] already. */
    fun receiver(
        payer: Payer = payouts.payer(),
        bylaws: Boolean = false,
    ): Receiver {
        val tenant = payer.tenant
        val accounts =
            Receiver(
                payer = payer,
                clearing = payouts.clearingAccount(tenant.id, "2091", "RECEIPTS_CLEARING"),
                held = schema.insertAccount(tenant.id, "2092", "LIABILITY"),
                income = schema.insertAccount(tenant.id, "2093", "LIABILITY"),
                suspense = schema.insertAccount(tenant.id, "2094", "LIABILITY"),
                mappingSet = tenant.mappingSet,
                otherBranch = payouts.tills.branch(tenant, "PAY-2"),
            )
        payouts.tills.linkBranches(payer.society)
        val own =
            mapOf(
                AccountRole.CASH to payer.society.cash,
                AccountRole.CLEARING to accounts.clearing,
                AccountRole.MEMBER_PAYABLE to accounts.held,
                AccountRole.PAYOUTS_CLEARING to payer.clearing,
                AccountRole.SUSPENSE to accounts.suspense,
            )
        val tenantSet = set(payer, own)
        payouts.tills.payments.store(tenant, "payments_mapping_set_id", tenantSet.toString())
        approveRules(accounts)
        if (!bylaws) approveBylaws(payer)
        products().forEach {
            it.mappingSets[tenant.id] = tenantSet
            it.branches[tenant.id] = tenant.branch
        }
        return accounts.copy(
            mappingSet =
                set(
                    payer,
                    mapOf(
                        AccountRole.PAYOUTS_CLEARING to payer.clearing,
                        AccountRole.SETTLEMENT to payer.bank,
                        AccountRole.CLEARING to accounts.clearing,
                        AccountRole.SUSPENSE to accounts.suspense,
                    ),
                ),
        )
    }

    /** A second set for a settlement account of [receiver], over a GL account of its own. */
    fun secondSet(receiver: Receiver): UUID =
        set(
            receiver.payer,
            mapOf(
                AccountRole.SETTLEMENT to
                    payouts.tills.payments.settlementAccount(receiver.tenant, "1019"),
                AccountRole.CLEARING to receiver.clearing,
            ),
        )

    /** An approved mapping set of [payer] with [roles]. */
    fun set(
        payer: Payer,
        roles: Map<AccountRole, UUID>,
    ): UUID =
        approvedMappingSet(
            context.getBean(AccountMappingSetService::class.java),
            payouts.tills.payments.ledger(payer.tenant),
            roles,
        ).id

    /** Has [member] owe [due] on [reference] of the product of [type], in [branch]. */
    @Suppress("LongParameterList") // A test states what differs from the defaults.
    fun owes(
        receiver: Receiver,
        member: UUID,
        type: ObligationType,
        due: String,
        reference: String = "${type.name}-1",
        branch: UUID = receiver.tenant.branch,
    ) {
        val product = product(type)
        product.branches[receiver.tenant.id] = branch
        product.owed[member] =
            product.owed[member].orEmpty() +
            Obligation(
                reference = reference,
                branchId = branch,
                due = BigDecimal(due),
                expected = BigDecimal(due),
                dueSince = receiver.payer.society.today,
                accepts = BigDecimal(due),
            )
    }

    /** The product that takes what is owed of [type]. */
    fun product(type: ObligationType): LedgerObligationProvider =
        products().single { it.type == type }

    private fun products(): List<LedgerObligationProvider> =
        context
            .getBeansOfType(ObligationProvider::class.java)
            .values
            .filterIsInstance<LedgerObligationProvider>()

    /** Each rule moves the whole of one fact from one role to another. */
    private fun approveRules(receiver: Receiver) {
        val clearing = AccountRole.CLEARING
        val held = AccountRole.MEMBER_PAYABLE
        rule(receiver, "RECEIPT_RECORDED", AccountRole.SETTLEMENT to clearing, "RECEIVED")
        rule(receiver, "EXCESS_HELD", clearing to held, "HELD")
        val suspense = AccountRole.SUSPENSE
        rule(receiver, "SUSPENSE_OPENED", clearing to suspense, "UNIDENTIFIED")
        rule(receiver, "SUSPENSE_RELEASED", suspense to clearing, "UNIDENTIFIED")
        rule(receiver, "SUSPENSE_REFUNDED", suspense to AccountRole.SETTLEMENT, "UNIDENTIFIED")
        rule(receiver, "HELD_MONEY_APPLIED", held to clearing, "HELD")
        rule(receiver, "HELD_MONEY_PAYOUT", held to AccountRole.PAYOUTS_CLEARING, "HELD")
        cashRule(receiver, "CASH_RECEIVED", AccountRole.CASH to "CASH_IN", clearing to "RECEIVED")
        cashRule(
            receiver,
            "CASH_PAID",
            AccountRole.PAYOUTS_CLEARING to "PAYOUT_CLEARED",
            AccountRole.CASH to "CASH_OUT",
        )
        payouts.tills.approveRule(
            receiver.tenant,
            receiver.payer.society.today,
            "CLEARING_MOVED",
            listOf(
                roleLeg(1, PostingSide.DEBIT, clearing).copy(amountSource = "CLEARING_OUT"),
                roleLeg(2, PostingSide.CREDIT, clearing).copy(amountSource = "CLEARING_IN"),
            ),
        )
        payouts.tills.approveRule(
            receiver.tenant,
            receiver.payer.society.today,
            LedgerObligationProvider.EVENT,
            listOf(
                roleLeg(1, PostingSide.DEBIT, clearing)
                    .copy(amountSource = LedgerObligationProvider.PAID),
                roleLeg(2, PostingSide.CREDIT, clearing).copy(
                    account = LegAccount.Fixed(receiver.income),
                    amountSource = LedgerObligationProvider.PAID,
                ),
            ),
        )
    }

    /** Cash moves in the till's branch and the other side in its own, so each has its own fact. */
    private fun cashRule(
        receiver: Receiver,
        event: String,
        debit: Pair<AccountRole, String>,
        credit: Pair<AccountRole, String>,
    ) = payouts.tills.approveRule(
        receiver.tenant,
        receiver.payer.society.today,
        event,
        listOf(
            roleLeg(1, PostingSide.DEBIT, debit.first).copy(amountSource = debit.second),
            roleLeg(2, PostingSide.CREDIT, credit.first).copy(amountSource = credit.second),
        ),
    )

    private fun rule(
        receiver: Receiver,
        event: String,
        roles: Pair<AccountRole, AccountRole>,
        fact: String,
    ) = payouts.tills.approveRule(
        receiver.tenant,
        receiver.payer.society.today,
        event,
        listOf(
            roleLeg(1, PostingSide.DEBIT, roles.first).copy(amountSource = fact),
            roleLeg(2, PostingSide.CREDIT, roles.second).copy(amountSource = fact),
        ),
    )

    /** By-laws in force that state nothing, so that every payment rule has its default. */
    private fun approveBylaws(payer: Payer) {
        val now = OffsetDateTime.now()
        dsl
            .insertInto(BYLAW_POLICY_VERSION)
            .set(BYLAW_POLICY_VERSION.ORGANISATION_ID, payer.tenant.id)
            .set(BYLAW_POLICY_VERSION.VERSION_NUMBER, 1)
            .set(BYLAW_POLICY_VERSION.STATUS, "APPROVED")
            .set(BYLAW_POLICY_VERSION.EFFECTIVE_FROM, LocalDate.of(2020, 1, 1))
            .set(BYLAW_POLICY_VERSION.PROPOSED_BY, payer.tenant.maker)
            .set(BYLAW_POLICY_VERSION.PROPOSED_AT, now)
            .set(BYLAW_POLICY_VERSION.DECIDED_BY, payer.tenant.checker)
            .set(BYLAW_POLICY_VERSION.DECIDED_AT, now)
            .set(BYLAW_POLICY_VERSION.CREATED_AT, now)
            .set(BYLAW_POLICY_VERSION.UPDATED_AT, now)
            .execute()
    }
}

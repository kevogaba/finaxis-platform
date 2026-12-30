package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.common.payments.Obligation
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.common.payments.ObligationPayment
import com.finaxis.platform.common.payments.ObligationProvider
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.common.payments.ObligationReversal
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.deposits.DepositTenantLookup
import com.finaxis.platform.deposits.application.product.DepositProductVersion
import com.finaxis.platform.deposits.application.product.DepositProductVersionStore
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

private val UUID_FORM = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

/**
 * Takes the part of a receipt that goes into a member's deposits, the only way money comes in
 * (#589, ADR 0068 N3). Undoing a receipt was decided by a second person there, so it asks for none
 * here.
 */
@Component
class DepositObligations(
    private val dues: DepositDues,
    private val deposits: MemberDepositReader,
    private val versions: DepositProductVersionStore,
    private val clearing: DepositClearing,
    private val movements: DepositMovementService,
    private val tenants: DepositTenantLookup,
) : ObligationProvider {
    override val type: ObligationType = ObligationType.DEPOSIT

    override fun owns(reference: String): Boolean = UUID_FORM.matches(reference)

    override fun unready(
        organisationId: UUID,
        on: LocalDate,
    ): String? =
        versions
            .allInForce(organisationId, on)
            .map { it.version }
            .firstOrNull { !clearing.takesFromReceipts(it, on) }
            ?.let { FamilyPolicy.of(it.family).creditEvent.name }

    override fun obligationsOf(query: ObligationQuery): List<Obligation> = dues.of(query)

    override fun excessTargetOf(query: ObligationQuery): Obligation? = dues.excessTarget(query)

    override fun apply(payment: ObligationPayment): ObligationOutcome {
        val (target, version) =
            named(payment)
                ?: return ObligationOutcome.Declined(DepositAccountErrors.PRODUCT_NOT_IN_FORCE)
        if (!clearing.takesFromReceipts(version, today(payment.organisationId))) {
            return ObligationOutcome.Declined(DepositAccountErrors.NOT_CLEARED_BY_RECEIPTS)
        }
        return movements.credit(
            CreditDepositCommand(
                organisationId = payment.organisationId,
                actorId = payment.actorId,
                memberId = payment.memberId,
                target = target,
                amount = payment.amount,
                sourceReference = "$RECEIPT_REFERENCE${payment.paymentReference}",
            ),
        )
    }

    override fun reverse(reversal: ObligationReversal): UUID =
        movements
            .undo(reversal.organisationId, reversal.actorId, reversal.journalEntryId)
            .journalEntryId

    /** The account or product the payment names and the terms in force, or null for none. */
    private fun named(payment: ObligationPayment): Pair<CreditTarget, DepositProductVersion>? {
        val id = UUID.fromString(payment.reference)
        val account =
            deposits
                .of(payment.organisationId, payment.memberId)
                .map { it.account }
                .firstOrNull { it.id == id }
        val version =
            versions
                .allInForce(payment.organisationId, today(payment.organisationId))
                .map { it.version }
                .firstOrNull { it.depositProductId == (account?.depositProductId ?: id) }
                ?: return null
        val policy = FamilyPolicy.of(version.family)
        val target =
            when {
                account != null -> CreditTarget.Account(id)
                policy.oneAccountEach -> CreditTarget.Product(policy, id)
                else -> return null
            }
        return target to version
    }

    private fun today(organisationId: UUID): LocalDate =
        checkNotNull(tenants.currentBusinessDate(organisationId))

    private companion object {
        const val RECEIPT_REFERENCE = "payment:"
    }
}

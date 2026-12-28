package com.finaxis.platform.shares.application.account

import com.finaxis.platform.common.payments.Obligation
import com.finaxis.platform.common.payments.ObligationOutcome
import com.finaxis.platform.common.payments.ObligationPayment
import com.finaxis.platform.common.payments.ObligationProvider
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.common.payments.ObligationReversal
import com.finaxis.platform.common.payments.ObligationType
import com.finaxis.platform.member.AdmittedMember
import com.finaxis.platform.member.AdmittedMembers
import com.finaxis.platform.shares.ShareTenantLookup
import com.finaxis.platform.shares.application.buildup.ShareBuildupRules
import com.finaxis.platform.shares.application.buildup.ShareBuildupStore
import com.finaxis.platform.shares.domain.ShareAccountStatus
import com.finaxis.platform.shares.domain.SharePostingEvent
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

private val UUID_FORM = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")

/**
 * What a member can pay for shares (#583, ADR 0067 O9): every product in force, of which only the
 * compulsory one the society asks its members to pay is ever due.
 */
@Component
class ShareDues(
    private val admitted: AdmittedMembers,
    private val reader: ShareAccountReader,
    private val clearing: ShareClearing,
    private val rules: ShareBuildupRules,
    private val buildup: ShareBuildupStore,
) {
    /** The obligations of the member of [query]; none while they may not add shares. */
    fun of(query: ObligationQuery): List<Obligation> {
        val organisation = query.organisationId
        val member =
            admitted.find(organisation, setOf(query.memberId)).singleOrNull() ?: return emptyList()
        val products = clearing.productsOn(organisation, query.on)
        if (products.isEmpty()) return emptyList()
        val accounts =
            reader
                .accounts(organisation, ShareAccountFilter(member.memberId), null, 0, products.size)
                .items
                .associateBy { it.shareProductId }
        val asked = buildup.compulsoryMinimum(organisation, query.on)?.shareProductId
        return products
            .map { it.product }
            .filter { accounts[it.id]?.status != ShareAccountStatus.CLOSED }
            .map { product ->
                val branch = accounts[product.id]?.branchId ?: member.homeBranchId
                val obligation =
                    if (product.id == asked) {
                        compulsory(query, member, product.id, branch)
                    } else {
                        open(product.id, branch)
                    }
                obligation.copy(name = product.name)
            }
    }

    private fun compulsory(
        query: ObligationQuery,
        member: AdmittedMember,
        productId: UUID,
        branchId: UUID,
    ): Obligation {
        val rule = rules.on(query.organisationId, query.on) ?: return open(productId, branchId)
        val shares =
            buildup.paidBy(query.organisationId, setOf(member.memberId))[member.memberId]
        val paid = shares?.paid ?: BigDecimal.ZERO
        val arrears = rule.arrears(member.admittedOn, shares?.firstPaidOn, paid, query.on)
        return open(productId, branchId).copy(
            due = arrears?.shortfall ?: BigDecimal.ZERO,
            expected = rule.expected(member.admittedOn, shares?.firstPaidOn, paid, query.on),
            dueSince = arrears?.dueOn,
        )
    }

    /** A product a member may pay into although nothing is due. The cap is judged when they do. */
    private fun open(
        productId: UUID,
        branchId: UUID,
    ) = Obligation(
        reference = productId.toString(),
        branchId = branchId,
        due = BigDecimal.ZERO,
        expected = BigDecimal.ZERO,
        dueSince = null,
        accepts = null,
    )
}

/**
 * Takes the part of a receipt that pays for shares (#583, ADR 0067 M1). An obligation is named by
 * its share product. Undoing a receipt was decided by a second person there, so it asks for none
 * here, and a payment that came this way is undone no other way.
 */
@Component
class ShareObligations(
    private val dues: ShareDues,
    private val clearing: ShareClearing,
    private val movements: ShareMovementService,
    private val reader: ShareAccountReader,
    private val tenants: ShareTenantLookup,
) : ObligationProvider {
    override val type: ObligationType = ObligationType.SHARES

    override fun owns(reference: String): Boolean = UUID_FORM.matches(reference)

    override fun unready(
        organisationId: UUID,
        on: LocalDate,
    ): String? =
        SharePostingEvent.SHARE_CONTRIBUTION.name.takeUnless {
            clearing.productsOn(organisationId, on).all { product ->
                clearing.takesFromReceipts(product, on)
            }
        }

    override fun obligationsOf(query: ObligationQuery): List<Obligation> = dues.of(query)

    override fun apply(payment: ObligationPayment): ObligationOutcome {
        val organisation = payment.organisationId
        val product = UUID.fromString(payment.reference)
        val today = checkNotNull(tenants.currentBusinessDate(organisation))
        if (!clearing.takesFromReceipts(organisation, product, today)) {
            return ObligationOutcome.Declined(ShareAccountErrors.NOT_CLEARED_BY_RECEIPTS)
        }
        return movements.credit(
            ContributeSharesCommand(
                organisationId = organisation,
                actorId = payment.actorId,
                memberId = payment.memberId,
                shareProductId = product,
                amount = payment.amount,
                sourceReference =
                    "${ShareMovementService.RECEIPT_REFERENCE}${payment.paymentReference}",
            ),
        )
    }

    override fun reverse(reversal: ObligationReversal): UUID {
        val organisation = reversal.organisationId
        val movement =
            checkNotNull(reader.contributionBy(organisation, reversal.journalEntryId)) {
                "The payment has no movement."
            }
        val account = checkNotNull(reader.account(organisation, movement.shareAccountId, null))
        val locked = movements.lockForReversal(account, movement, reversal.actorId)
        return movements
            .reverse(locked, movement, reversal.reason, reversal.actorId)
            .journalEntryId
    }
}

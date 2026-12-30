package com.finaxis.platform.payments.application.receipt

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.member.MemberStandings
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.allocation.AllocationPlanner
import com.finaxis.platform.payments.application.allocation.AllocationRequest
import com.finaxis.platform.payments.application.allocation.ObligationProviders
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.domain.AllocationPlan
import com.finaxis.platform.payments.domain.OpenObligation
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What a member can pay on [businessDate], and what an amount would pay, when one was given. */
data class MemberObligations(
    val memberId: UUID,
    val currencyCode: String,
    val businessDate: LocalDate,
    val open: List<OpenObligation>,
    val plan: AllocationPlan?,
) {
    override fun toString(): String = "MemberObligations(memberId=$memberId)"
}

/**
 * What a member's money would pay, for whoever is about to record it (ADR 0067 M5). It is the
 * answer of the planner that a receipt uses, with nothing locked: the receipt decides again.
 */
@Service
@Transactional(readOnly = true)
class MemberObligationQueryService(
    private val guard: PaymentPermissionGuard,
    private val standings: MemberStandings,
    private val tenants: PaymentTenantLookup,
    private val providers: ObligationProviders,
    private val planner: AllocationPlanner,
) {
    /**
     * What [memberId] can pay and, with an [amount], how the by-laws would split it. It is open to
     * whoever may record a receipt in some branch, of any member, as recording one is.
     */
    @GatedRead
    fun obligations(
        actor: PaymentActor,
        memberId: UUID,
        amount: BigDecimal?,
    ): MemberObligations {
        val organisation = actor.organisationId
        guard.mutationBranchVisibility(
            actor.actorId,
            organisation,
            PaymentPermissions.RECEIPT_RECORD,
        )
        val standing = standings.of(organisation, memberId) ?: throw ResourceNotFoundException()
        if (standing.status == MemberStandingStatus.EXITED) {
            conflict(PaymentErrors.RECEIPT_MEMBER_LEFT, "The member has left the society.")
        }
        val today =
            tenants.currentBusinessDate(organisation)
                ?: conflict(PaymentErrors.DAY_NOT_OPEN, "The society has no business date.")
        val currency =
            checkNotNull(tenants.functionalCurrency(organisation)) { "Unknown organisation." }
        val query = ObligationQuery(organisation, memberId, today)
        return MemberObligations(
            memberId = memberId,
            currencyCode = currency,
            businessDate = today,
            open = providers.openOf(query),
            plan = amount?.let { planner.plan(AllocationRequest(query, it, currency, null)) },
        )
    }
}

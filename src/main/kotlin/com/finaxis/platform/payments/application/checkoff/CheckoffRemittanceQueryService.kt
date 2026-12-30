package com.finaxis.platform.payments.application.checkoff

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/** A page of a remittance's lines, and the currency of their amounts. */
data class CheckoffRemittanceLines(
    val currencyCode: String,
    val page: PaymentPage<CheckoffRemittanceLine>,
)

/** What a remittance comes to, and the currency of its amounts. */
data class CheckoffRemittanceTotals(
    val currencyCode: String,
    val summary: RemittanceSummary,
)

/** A remittance and the currency of its amounts. */
data class CheckoffRemittanceView(
    val remittance: CheckoffRemittance,
    val currencyCode: String,
)

/** Reads what employers say they deducted (#581), tenant-wide like the cycles. */
@Service
@Transactional(readOnly = true)
class CheckoffRemittanceQueryService(
    private val guard: PaymentPermissionGuard,
    private val cycles: CheckoffStore,
    private val remittances: CheckoffRemittanceStore,
) {
    /** A page of the remittances of one cycle, the latest first. */
    @GatedRead
    fun list(
        actor: PaymentActor,
        cycleId: UUID,
        page: Int,
        size: Int,
    ): PaymentPage<CheckoffRemittanceView> {
        require(actor)
        requireValidPage(page, size)
        val cycle = cycleOf(actor, cycleId)
        val found = remittances.list(cycle, page, size)
        return PaymentPage(
            found.items.map { CheckoffRemittanceView(it, cycle.currencyCode) },
            found.totalItems,
        )
    }

    /** One remittance; another tenant's is not found. */
    @GatedRead
    fun get(
        actor: PaymentActor,
        remittanceId: UUID,
    ): CheckoffRemittanceView {
        require(actor)
        return viewOf(actor, remittanceId)
    }

    /** A page of its lines in the order of the file, those it leaves out last. */
    @GatedRead
    fun lines(
        actor: PaymentActor,
        remittanceId: UUID,
        filter: RemittanceLineFilter,
        page: Int,
        size: Int,
    ): CheckoffRemittanceLines {
        require(actor)
        requireValidPage(page, size)
        val view = viewOf(actor, remittanceId)
        return CheckoffRemittanceLines(
            view.currencyCode,
            remittances.lines(view.remittance, filter, page, size),
        )
    }

    /** What it comes to for each difference, and how far its crediting is. */
    @GatedRead
    fun summary(
        actor: PaymentActor,
        remittanceId: UUID,
    ): CheckoffRemittanceTotals {
        require(actor)
        val view = viewOf(actor, remittanceId)
        return CheckoffRemittanceTotals(
            view.currencyCode,
            remittances.summary(view.remittance),
        )
    }

    private fun viewOf(
        actor: PaymentActor,
        remittanceId: UUID,
    ): CheckoffRemittanceView {
        val remittance =
            remittances.find(actor.organisationId, remittanceId)
                ?: throw ResourceNotFoundException()
        return CheckoffRemittanceView(
            remittance,
            cycleOf(actor, remittance.cycleId).currencyCode,
        )
    }

    private fun cycleOf(
        actor: PaymentActor,
        cycleId: UUID,
    ): CheckoffCycle =
        cycles.find(actor.organisationId, cycleId) ?: throw ResourceNotFoundException()

    private fun require(actor: PaymentActor) =
        guard.requireTenantPermission(
            actor.actorId,
            actor.organisationId,
            PaymentPermissions.CHECKOFF_VIEW,
        )
}

package com.finaxis.platform.payments.application.dayend

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.payments.PaymentPermissionGuard
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.ReconciliationAuditCommands
import com.finaxis.platform.payments.application.conflict
import com.finaxis.platform.payments.application.query.PaymentActor
import com.finaxis.platform.payments.application.requirePaymentReason
import com.finaxis.platform.payments.domain.PaymentPermissions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** The kinds of things a day may end without. */
enum class CarriedKind {
    /** An account whose statement is missing. */
    STATEMENT,

    /** Unidentified money past its last day. */
    SUSPENSE_ITEM,

    /** A difference between a statement and the books past its last day. */
    RECONCILIATION_EXCEPTION,
}

/** One thing that stays open: a settlement account, a suspense item or an exception. */
data class CarriedSubject(
    val kind: CarriedKind,
    val id: UUID,
)

/** Why [subject] stays open when [businessDate] ends; it says nothing of the next day. */
data class DayEndCarryForward(
    val id: UUID,
    val organisationId: UUID,
    val businessDate: LocalDate,
    val subject: CarriedSubject,
    val reason: String,
    val createdBy: UUID,
    val createdAt: OffsetDateTime,
)

/** Stores what is carried forward. */
interface DayEndCarryForwardStore {
    /** Whether [subject] stops [businessDate] and nothing explains it yet; null if unknown. */
    fun stopsTheDay(
        organisationId: UUID,
        subject: CarriedSubject,
        businessDate: LocalDate,
    ): Boolean?

    /** Records the reason, or null when [subject] is explained for that day already. */
    fun insert(
        organisationId: UUID,
        subject: CarriedSubject,
        businessDate: LocalDate,
        stated: StatedReason,
    ): DayEndCarryForward?

    /** A page, the latest first, of one day when [businessDate] is given. */
    fun list(
        organisationId: UUID,
        businessDate: LocalDate?,
        page: Int,
        size: Int,
    ): PaymentPage<DayEndCarryForward>
}

/** What [actorId] typed. */
data class StatedReason(
    val actorId: UUID,
    val reason: String,
)

/**
 * Says why a statement, unidentified money or an exception stays open for one business day (#582,
 * ADR 0067 M14), so that the day may end. What is still open the next day is explained again.
 */
@Service
@Transactional
class DayEndCarryForwardService(
    private val guard: PaymentPermissionGuard,
    private val tenants: PaymentTenantLookup,
    private val store: DayEndCarryForwardStore,
    private val auditService: AuditService,
) {
    /** Carries [subject] past the open business day; refused when it does not stop the day. */
    fun carry(
        actor: PaymentActor,
        subject: CarriedSubject,
        reason: String?,
    ): DayEndCarryForward {
        require(actor, PaymentPermissions.DAY_END_CARRY_FORWARD)
        val stated = StatedReason(actor.actorId, requirePaymentReason(reason))
        val today =
            tenants.lockOpenBusinessDate(actor.organisationId)
                ?: conflict(PaymentErrors.DAY_NOT_OPEN, "The business day is not open.")
        val stops =
            store.stopsTheDay(actor.organisationId, subject, today)
                ?: throw ResourceNotFoundException()
        val carried =
            (if (stops) store.insert(actor.organisationId, subject, today, stated) else null)
                ?: conflict(
                    PaymentErrors.CARRY_FORWARD_NOT_NEEDED,
                    "It does not stop the day, or its reason was given already.",
                )
        auditService.record(ReconciliationAuditCommands.carriedForward(carried))
        return carried
    }

    /** What was carried forward, the latest first. */
    @GatedRead
    @Transactional(readOnly = true)
    fun list(
        actor: PaymentActor,
        businessDate: LocalDate?,
        page: Int,
        size: Int,
    ): PaymentPage<DayEndCarryForward> {
        require(actor, PaymentPermissions.STATEMENT_VIEW)
        requireValidPage(page, size)
        return store.list(actor.organisationId, businessDate, page, size)
    }

    private fun require(
        actor: PaymentActor,
        permission: String,
    ) = guard.requireTenantPermission(actor.actorId, actor.organisationId, permission)
}

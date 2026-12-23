package com.finaxis.platform.member.application.bylaw

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberFunctionalCurrencyLookup
import com.finaxis.platform.member.application.MemberAuditCommands
import com.finaxis.platform.member.application.MemberErrors
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.BylawStatus
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** The rules a proposal and its decisions share (#534). */
@Component
class BylawPolicyChecks(
    private val store: BylawPolicyStore,
    private val currencies: MemberFunctionalCurrencyLookup,
    private val businessDates: MemberBusinessDateLookup,
    private val auditService: AuditService,
) {
    /** The tenant's functional currency, the only one a money value takes. */
    fun functionalCurrency(organisationId: UUID): String =
        checkNotNull(currencies.functionalCurrency(organisationId)) { "Unknown organisation." }

    /** Refuses a start outside years 1 to 9999, before it reaches the database. */
    fun requireCalendarDate(date: LocalDate) {
        if (date.year !in 1..MAX_YEAR) {
            throw InvalidOperationException(
                code = BylawErrors.DATE_INVALID,
                safeDetail = "A by-law date must fall in a year from 1 to 9999.",
            )
        }
    }

    /**
     * Requires [from] from the business date to one year after it, so that a mistyped year cannot
     * block later versions for long. The date is locked `FOR SHARE` until the
     * transaction ends when [lock] is set.
     */
    fun requireStartInWindow(
        organisationId: UUID,
        from: LocalDate,
        lock: Boolean,
    ) {
        val today =
            if (lock) {
                businessDates.lockCurrentBusinessDate(organisationId)
            } else {
                businessDates.currentBusinessDate(organisationId)
            }
        val date =
            today ?: throw ConflictException(
                code = MemberErrors.BUSINESS_DATE_MISSING,
                safeDetail = "The organisation has no business date.",
            )
        if (from.isBefore(date)) {
            refuseStart(
                BylawErrors.EFFECTIVE_FROM_PAST,
                "The by-laws must start on or after the business date.",
            )
        }
        if (from.isAfter(date.plusYears(1))) {
            refuseStart(
                BylawErrors.EFFECTIVE_FROM_TOO_FAR,
                "The by-laws must start within one year of the business date.",
            )
        }
    }

    private fun refuseStart(
        code: String,
        detail: String,
    ): Nothing = throw InvalidOperationException(code = code, safeDetail = detail)

    /** Requires a successor to start strictly after the approved version it follows. */
    fun requireAfter(
        predecessor: BylawPolicyVersion?,
        from: LocalDate,
    ) {
        if (predecessor != null && !from.isAfter(predecessor.effectiveFrom)) {
            throw InvalidOperationException(
                code = BylawErrors.STARTS_BEFORE_PREDECESSOR,
                safeDetail = "The by-laws must start after the version they follow.",
            )
        }
    }

    /** Locks the version `FOR UPDATE` (404 when not this tenant's) and requires it PENDING. */
    fun lockPending(
        organisationId: UUID,
        versionId: UUID,
    ): BylawPolicyVersion {
        val version =
            store.find(organisationId, versionId, forUpdate = true)
                ?: throw ResourceNotFoundException()
        if (version.status != BylawStatus.PENDING) throw notPending()
        return version
    }

    /** The refusal of an act on a version that is not pending. */
    fun notPending(): ConflictException =
        ConflictException(
            code = BylawErrors.NOT_PENDING,
            safeDetail = "The by-law version is not pending.",
        )

    /** Records the refusal `DENIED` in its own transaction, then raises the 403. */
    fun deny(
        action: String,
        actor: MemberActor,
        version: BylawPolicyVersion,
        code: String,
        detail: String,
    ): Nothing {
        auditService.recordIndependently(
            MemberAuditCommands.bylawDenied(action, actor.actorId, version, code),
        )
        throw ForbiddenOperationException(code = code, safeDetail = detail)
    }

    private companion object {
        const val MAX_YEAR = 9999
    }
}

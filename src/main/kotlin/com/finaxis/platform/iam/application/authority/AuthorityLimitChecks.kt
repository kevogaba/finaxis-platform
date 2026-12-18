package com.finaxis.platform.iam.application.authority

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.iam.application.port.outbound.IamAdministrationPersistence
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.iam.domain.MembershipStatus
import com.finaxis.platform.iam.domain.RoleStatus
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.application.BusinessDateStore
import com.finaxis.platform.lifecycle.domain.CalendarDateBounds
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The subject a limit names: its type, and the id of the role or the user it is for. */
data class AuthoritySubject(
    val type: AuthoritySubjectType,
    val id: UUID,
)

/**
 * The rules a limit proposal and its decisions share (#508, ADR 0060 K, L and M): the platform
 * organisation's refusal, the subject, the self rule of Q12, the functional currency, the amount,
 * the window, the business date and the successor's start.
 *
 * Refusals that concern a second person or a self-grant are recorded `DENIED` before they are
 * raised (decision L); a validation refusal is raised plainly, as the calendar's are.
 */
@Component
class AuthorityLimitChecks(
    private val permissionGuard: PermissionGuard,
    private val persistence: IamAdministrationPersistence,
    private val resolution: AuthorityLimitResolutionStore,
    private val businessDates: BusinessDateStore,
    private val audit: AuthorityLimitAudit,
) {
    /**
     * Refuses an act on the `PLATFORM` organisation (403), recorded `DENIED` first. An authority
     * limit is a tenant's, and the platform organisation holds none.
     */
    fun requireTenantOrganisation(
        act: AuthorityLimitAct,
        organisation: UUID,
        actor: UUID,
        limitId: UUID?,
    ) {
        if (organisation != PlatformOrganisation.ID) return
        audit.refused(act, actor, organisation, limitId, AuthorityLimitErrors.PLATFORM_ORGANISATION)
        throw ForbiddenOperationException(
            code = AuthorityLimitErrors.PLATFORM_ORGANISATION,
            safeDetail = "The platform organisation holds no authority limits.",
        )
    }

    /**
     * Checks the subject of [command] and returns the subject's key: the role's id, or the user's
     * id. The order is the contract (ADR 0044): the shape of the subject first (no lookup), then
     * the self rule of decision L, which runs before any lookup of the subject's row, and only
     * then the subject's own lookup. A role must be known and not archived; a user must hold a
     * membership that is not revoked.
     */
    fun requireProposalSubject(
        organisation: UUID,
        actor: UUID,
        command: ProposeAuthorityLimitCommand,
    ): AuthoritySubject {
        val id = subjectOf(command) ?: throw subjectInvalid()
        val subject = AuthoritySubject(command.subjectType, id)
        requireNotSelfWithoutAssignSelf(
            act = AuthorityLimitAct.PROPOSE,
            organisation = organisation,
            actor = actor,
            subject = subject,
            limitId = null,
        )
        when (subject.type) {
            AuthoritySubjectType.ROLE -> requireRoleNotArchived(organisation, subject.id)
            AuthoritySubjectType.USER -> requireTenantMember(organisation, subject.id)
        }
        return subject
    }

    /**
     * The self rule of Q12 (ADR 0060, decision L): a limit on oneself, or on a role the caller
     * holds at any scope, widens one's own authority, so it also needs `user.assign_self`
     * tenant-wide. The refusal is recorded `DENIED` under [act] with
     * [AuthorityLimitErrors.SELF_RULE] as its reason, then raised as the named 403 of
     * `user.assign_self`.
     *
     * For a role subject the role row is locked (`FOR NO KEY UPDATE`, through
     * `IamAdministrationPersistence.lockRole`) before its holders are read, so a concurrent
     * assignment to the role waits until this transaction ends. Callers must run inside a
     * transaction. An unknown role has no holders, so it is not "self" and reaches its own lookup.
     */
    fun requireNotSelfWithoutAssignSelf(
        act: AuthorityLimitAct,
        organisation: UUID,
        actor: UUID,
        subject: AuthoritySubject,
        limitId: UUID?,
    ) {
        if (!isSelf(organisation, actor, subject)) return
        try {
            permissionGuard.requireTenantPermission(actor, organisation, SELF_ASSIGN)
        } catch (refusal: ForbiddenOperationException) {
            audit.refused(act, actor, organisation, limitId, AuthorityLimitErrors.SELF_RULE)
            throw refusal
        }
    }

    /** Requires [code] to be the tenant's functional currency (decision E). */
    fun requireFunctionalCurrency(
        organisation: UUID,
        code: String,
    ) {
        if (resolution.functionalCurrencyOf(organisation) != code) {
            throw InvalidOperationException(
                code = AuthorityLimitErrors.CURRENCY_NOT_FUNCTIONAL,
                safeDetail = "An authority limit is kept in the functional currency only.",
            )
        }
    }

    /**
     * Requires [amount] to be non-negative, at most six decimals and at most seventeen integer
     * digits: the `NUMERIC(23, 6)` the limit is stored in (decision D).
     */
    fun requireAdmissibleAmount(amount: BigDecimal) {
        val integerDigits = amount.precision() - amount.scale()
        val admissible =
            amount.signum() >= 0 && amount.scale() <= MAX_SCALE &&
                integerDigits <= MAX_INTEGER_DIGITS
        if (!admissible) {
            throw InvalidOperationException(
                code = AuthorityLimitErrors.AMOUNT_INVALID,
                safeDetail = "The amount is not a valid limit.",
            )
        }
    }

    /** Requires the window to end on or after its start, when it ends at all. */
    fun requireWindow(
        from: LocalDate,
        to: LocalDate?,
    ) {
        if (to != null && to.isBefore(from)) {
            throw InvalidOperationException(
                code = AuthorityLimitErrors.WINDOW_INVALID,
                safeDetail = "The window ends before it starts.",
            )
        }
    }

    /**
     * Requires [from] on or after the tenant's current business date (decision K): a limit never
     * starts before the current business date (a start on it is allowed: see ERD open item 13).
     */
    fun requireNotBeforeBusinessDate(
        organisation: UUID,
        from: LocalDate,
    ) {
        val today =
            businessDates.current(organisation)?.currentBusinessDate
                ?: throw businessDateMissing()
        if (from.isBefore(today)) throw effectiveFromPast()
    }

    /**
     * Locks the business date `FOR SHARE` and requires [from] on or after it (decisions H and K).
     * An approval takes this lock after its row locks, so a day already reached never changes
     * under the approval that starts a limit on it.
     */
    fun requireNotBeforeLockedBusinessDate(
        organisation: UUID,
        from: LocalDate,
    ) {
        val today =
            businessDates.lockCurrentForPosting(organisation)?.currentBusinessDate
                ?: throw businessDateMissing()
        if (from.isBefore(today)) throw effectiveFromPast()
    }

    /**
     * Requires a reason that is not blank and holds at most 500 code points, and returns its
     * length in code points (decision N of the plan: a rejection carries a reason).
     */
    fun requireReason(reason: String?): Int {
        if (reason.isNullOrBlank()) {
            throw InvalidOperationException(
                code = AuthorityLimitErrors.REASON_REQUIRED,
                safeDetail = "A reason is required.",
            )
        }
        val length = reason.codePointCount(0, reason.length)
        if (length > MAX_REASON_LENGTH) {
            throw InvalidOperationException(
                code = AuthorityLimitErrors.REASON_TOO_LONG,
                safeDetail = "The reason is longer than 500 characters.",
            )
        }
        return length
    }

    /**
     * Requires a successor to start strictly after [predecessor], the approved limit of the same
     * key it follows (decision K), when that limit is still open or runs into [from]. Approval
     * supersedes it, so the two windows never overlap. The caller supplies the predecessor it has
     * read: an approval passes the row it already holds locked, a proposal its own unlocked read.
     */
    fun requireStartsAfterPredecessor(
        predecessor: AuthorityLimit?,
        from: LocalDate,
    ) {
        val latest = predecessor ?: return
        if (latest.windowReaches(from) && !from.isAfter(latest.effectiveFrom)) {
            throw InvalidOperationException(
                code = AuthorityLimitErrors.STARTS_BEFORE_PREDECESSOR,
                safeDetail = "The limit must start after the limit it follows.",
            )
        }
    }

    private fun subjectOf(command: ProposeAuthorityLimitCommand): UUID? =
        when (command.subjectType) {
            AuthoritySubjectType.ROLE -> command.roleId.takeIf { command.userId == null }
            AuthoritySubjectType.USER -> command.userId.takeIf { command.roleId == null }
        }

    /**
     * Requires the role to be known and not archived. A DISABLED role passes (decision M): only
     * an archived one is terminal.
     */
    private fun requireRoleNotArchived(
        organisation: UUID,
        roleId: UUID,
    ) {
        val role = persistence.findRole(organisation, roleId) ?: throw ResourceNotFoundException()
        if (role.status == RoleStatus.ARCHIVED) {
            throw ConflictException(
                code = AuthorityLimitErrors.ROLE_ARCHIVED,
                safeDetail = "An archived role takes no authority limit.",
            )
        }
    }

    private fun requireTenantMember(
        organisation: UUID,
        userId: UUID,
    ) {
        val membership = persistence.membership(organisation, userId)
        if (membership == null || membership.status == MembershipStatus.REVOKED) {
            throw InvalidOperationException(
                code = AuthorityLimitErrors.USER_NOT_MEMBER,
                safeDetail = "The user is not a member of the organisation.",
            )
        }
    }

    private fun isSelf(
        organisation: UUID,
        actor: UUID,
        subject: AuthoritySubject,
    ): Boolean =
        when (subject.type) {
            AuthoritySubjectType.USER -> {
                subject.id == actor
            }

            AuthoritySubjectType.ROLE -> {
                val own = persistence.membership(organisation, actor)?.id
                // Locked before the holders are read, so the answer holds until commit (ADR 0035).
                persistence.lockRole(organisation, subject.id)
                own != null && own in persistence.membershipIdsWithRole(organisation, subject.id)
            }
        }

    private fun businessDateMissing(): ConflictException =
        ConflictException(
            code = AuthorityLimitErrors.BUSINESS_DATE_MISSING,
            safeDetail = "The organisation has no business date.",
        )

    private fun effectiveFromPast(): InvalidOperationException =
        InvalidOperationException(
            code = AuthorityLimitErrors.EFFECTIVE_FROM_PAST,
            safeDetail = "The limit must start on or after the business date.",
        )

    private fun subjectInvalid(): InvalidOperationException =
        InvalidOperationException(
            code = AuthorityLimitErrors.SUBJECT_INVALID,
            safeDetail = "The limit must name exactly one role or one user, as its type says.",
        )

    private companion object {
        /** The scale of the stored amount (`NUMERIC(23, 6)`, decision D). */
        const val MAX_SCALE = 6

        /** The integer digits of the stored amount: 23 less the six decimals. */
        const val MAX_INTEGER_DIGITS = 17

        /** The permission that lets a holder widen their own authority (ADR 0044). */
        const val SELF_ASSIGN = "user.assign_self"

        /** The most code points a rejection's reason may hold (a reason is 1-500 code points). */
        const val MAX_REASON_LENGTH = 500
    }
}

/**
 * Refuses a window date outside years 1 to 9999 (`CalendarDateBounds`, the business calendar's own
 * bound, #507) as a 422 [AuthorityLimitErrors.WINDOW_INVALID], before any lookup or write of the
 * subject, so an out-of-range year never reaches PostgreSQL (a 500). Unaudited, as the calendar's
 * refusal is; the detail names no date.
 */
internal fun requireLimitDatesWithinCalendar(
    from: LocalDate,
    to: LocalDate?,
) {
    val outOfRange = listOfNotNull(from, to).any { !CalendarDateBounds.isWithin(it) }
    if (outOfRange) {
        throw InvalidOperationException(
            code = AuthorityLimitErrors.WINDOW_INVALID,
            safeDetail = "A limit date must fall in a year from 1 to 9999.",
        )
    }
}

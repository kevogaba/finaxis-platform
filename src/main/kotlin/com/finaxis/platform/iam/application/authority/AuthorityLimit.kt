package com.finaxis.platform.iam.application.authority

import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.iam.domain.AuthorityLimitStatus
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * One authority limit row as the application reads it (ERD "Column definitions for the #508
 * table"). [operationClass] is the act class the limit governs, stored by its name. [subjectKey]
 * is the role or the user the row names, the one column the exclusion constraint keys on.
 */
data class AuthorityLimit(
    val id: UUID,
    val organisationId: UUID,
    val subjectType: AuthoritySubjectType,
    val roleId: UUID?,
    val userId: UUID?,
    val operationClass: AuthorityOperationClass,
    val currencyCode: String,
    val maxAmount: BigDecimal,
    val effectiveFrom: LocalDate,
    val effectiveTo: LocalDate?,
    val status: AuthorityLimitStatus,
    val proposedBy: UUID,
    val proposedAt: Instant,
    val decidedBy: UUID?,
    val decidedAt: Instant?,
    val decisionReason: String?,
    val rowVersion: Long,
) {
    /** The role or the user the row names: `COALESCE(role_id, user_id)`. */
    val subjectKey: UUID
        get() = roleId ?: requireNotNull(userId) { "an authority limit names a role or a user" }

    /**
     * Whether this limit's window still holds [from]: it is open, or it ends on or after [from].
     * A successor starting on [from] takes over its dates, so it must supersede this limit
     * (ADR 0060 K). The one place this rule lives, shared by the proposal and the approval.
     */
    fun windowReaches(from: LocalDate): Boolean = effectiveTo?.isBefore(from) != true
}

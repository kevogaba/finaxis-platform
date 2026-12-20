package com.finaxis.platform.iam.application.authority

import com.finaxis.platform.common.authority.AuthorityLimitOutcome
import com.finaxis.platform.common.authority.AuthorityLimitQuery
import com.finaxis.platform.common.authority.AuthorityLimits
import com.finaxis.platform.iam.domain.AuthorityLimitRule
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.lifecycle.application.BusinessDateStore
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

/**
 * The [AuthorityLimits] port implemented over `authority_limit` (ADR 0060, W5 and Q11).
 *
 * The resolver runs inside the caller's transaction and refuses to run without one: the
 * `MANDATORY` propagation makes Spring throw `IllegalTransactionStateException` at the proxy,
 * before any read, so a limit is never judged on a snapshot the act does not share. It takes no
 * blocking lock on limit rows (a `SERIALIZABLE` caller's reads do take predicate locks). The
 * adopter's own lock orders the act, and a limit committed concurrently governs the next act;
 * both are valid serial orders, and an act is judged on the limits its own transaction's
 * snapshot shows. Limit decisions never run at `SERIALIZABLE`, so they never abort a guarded act
 * with a serialization failure (PostgreSQL tracks a read-write conflict only between two
 * `SERIALIZABLE` transactions).
 *
 * The check, in order:
 * 1. a negative amount is a caller's programming error ([IllegalArgumentException]);
 * 2. an unknown organisation is a programming error, and so is a currency other than the tenant's
 *    functional one: a limit is kept in the functional currency only (W5);
 * 3. the date is the tenant's current business date, not the posting date; with no business date
 *    the answer is [AuthorityLimitOutcome.NONE_CONFIGURED], as it is for a tenant with no limit
 *    configured at all, so behaviour is unchanged until a tenant opts in (D10);
 * 4. the roles the actor holds at the act's scope, then the limits in force for the actor or one
 *    of those roles, for the operation class, currency and date;
 * 5. [AuthorityLimitRule.resolve]: a user limit replaces every role limit, otherwise the highest
 *    role limit governs (Q11).
 */
@Component
class AuthorityLimitResolver(
    private val resolution: AuthorityLimitResolutionStore,
    private val businessDates: BusinessDateStore,
) : AuthorityLimits {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun check(query: AuthorityLimitQuery): AuthorityLimitOutcome {
        require(query.amount.signum() >= 0) { "The act's amount must not be negative." }
        val functional =
            requireNotNull(resolution.functionalCurrencyOf(query.organisationId)) {
                "Unknown organisation."
            }
        require(query.currencyCode == functional) {
            "An authority limit is judged in the tenant's functional currency only."
        }
        val onDate =
            businessDates.current(query.organisationId)?.currentBusinessDate
                ?: return AuthorityLimitOutcome.NONE_CONFIGURED
        val roles = resolution.heldRoleIds(query.organisationId, query.actorId, query.branchId)
        val inForce =
            resolution.limitsInForce(
                LimitsInForceQuery(
                    organisationId = query.organisationId,
                    operationClass = query.operationClass,
                    currencyCode = query.currencyCode,
                    onDate = onDate,
                    userId = query.actorId,
                    roleIds = roles,
                ),
            )
        val userLimit =
            inForce.firstOrNull { it.subjectType == AuthoritySubjectType.USER }?.maxAmount
        val roleLimits =
            inForce.filter { it.subjectType == AuthoritySubjectType.ROLE }.map { it.maxAmount }
        return AuthorityLimitRule.resolve(query.amount, userLimit, roleLimits)
    }
}

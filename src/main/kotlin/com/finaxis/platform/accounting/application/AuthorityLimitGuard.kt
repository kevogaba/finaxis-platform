package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.authority.AuthorityLimitOutcome
import com.finaxis.platform.common.authority.AuthorityLimitQuery
import com.finaxis.platform.common.authority.AuthorityLimits
import com.finaxis.platform.common.authority.AuthorityOperationClass
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/**
 * The accounting side of the authority limit port (ADR 0060 W5 and D10, #508): an act over the
 * actor's limit for its class is refused with [PostingErrorCodes.AUTHORITY_LIMIT_EXCEEDED], and
 * every other answer (within, or no limit configured) changes nothing.
 *
 * The refusal goes through [AccountingControls.refuse], so its `DENIED` row is written
 * independently and survives the rollback. That row names the class of act (`operationClass`) and
 * never the amount, the limit or the currency. The check joins the caller's transaction and must
 * run under the act's own lock: the manual-journal approval under the draft's header lock, the
 * reversal under the original's advisory lock.
 */
@Component
class AuthorityLimitGuard(
    private val limits: AuthorityLimits,
    private val controls: AccountingControls,
) {
    /**
     * Refuses [attempt] when [amount], the act's functional amount in [functionalCurrencyCode] (the
     * tenant's functional currency), is over the actor's limit for [operationClass] at [branchId].
     * Within and no-limit return quietly.
     */
    fun requireWithinLimit(
        attempt: ControlAttempt,
        operationClass: AuthorityOperationClass,
        branchId: UUID?,
        amount: BigDecimal,
        functionalCurrencyCode: String,
    ) {
        val outcome =
            limits.check(
                AuthorityLimitQuery(
                    organisationId = attempt.organisationId,
                    actorId = attempt.actorId,
                    branchId = branchId,
                    operationClass = operationClass,
                    amount = amount,
                    currencyCode = functionalCurrencyCode,
                ),
            )
        if (outcome == AuthorityLimitOutcome.OVER) {
            controls.refuse(
                attempt,
                ForbiddenOperationException(
                    code = PostingErrorCodes.AUTHORITY_LIMIT_EXCEEDED,
                    safeDetail = "The amount is above your authority limit for this act.",
                ),
                mapOf(AccountingAuditCommands.OPERATION_CLASS to operationClass.name),
            )
        }
    }
}

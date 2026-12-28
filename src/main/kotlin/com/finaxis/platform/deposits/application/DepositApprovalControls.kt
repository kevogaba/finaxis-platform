package com.finaxis.platform.deposits.application

import com.finaxis.platform.deposits.domain.DepositRequestKind
import java.util.UUID

/** The deposit acts whose second person a tenant may switch off (ADR 0068 N13). */
enum class DepositApprovalAct {
    /** The approval of a deposit product's terms. */
    PRODUCT_TERMS,

    /** Freezing or releasing an account, and the other acts of a [DepositRequestKind]. */
    ACCOUNT_REQUEST,

    /** Placing or releasing a legal hold. */
    LEGAL_HOLD,

    /** The interest declared on BOSA deposits. */
    INTEREST,

    /** Unclaimed savings that leave their account. */
    UNCLAIMED,

    /** Paying a member's loan from their deposits. */
    OFFSET,
    ;

    /** The acts of the account requests. */
    companion object {
        /** The act whose switch decides on a request of [kind]. */
        fun of(kind: DepositRequestKind): DepositApprovalAct =
            when (kind) {
                DepositRequestKind.PLACE_HOLD, DepositRequestKind.RELEASE_HOLD -> LEGAL_HOLD
                else -> ACCOUNT_REQUEST
            }
    }
}

/** Whether a tenant keeps the second person on a deposit approval (ADR 0068 N13, ADR 0066). */
interface DepositApprovalControls {
    /**
     * Whether [act] refuses the person who asked for it in [organisationId]. It holds the
     * organisation row `FOR SHARE` until the caller's transaction ends, so an approval never acts
     * on a value that a committed change replaced. Requires a transaction.
     */
    fun requiresSecondPerson(
        organisationId: UUID,
        act: DepositApprovalAct,
    ): Boolean
}

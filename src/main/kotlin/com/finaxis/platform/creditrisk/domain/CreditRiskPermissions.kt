package com.finaxis.platform.creditrisk.domain

/** The permission codes of credit risk (ADR 0070, block `48000000-...`). */
object CreditRiskPermissions {
    /** See who stands for a loan, for how much, and what of theirs is held (#625). */
    const val GUARANTEE_VIEW = "guarantee.view"

    /** Ask a member to stand for a loan, take that back, and propose one for another. */
    const val GUARANTEE_CAPTURE = "guarantee.capture"

    /** Approve that one guarantor takes the place of another. */
    const val GUARANTEE_APPROVE = "guarantee.approve"
}

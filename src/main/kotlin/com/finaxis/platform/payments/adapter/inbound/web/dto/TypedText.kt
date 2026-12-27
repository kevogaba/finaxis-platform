package com.finaxis.platform.payments.adapter.inbound.web.dto

// The answer of a change is kept for its replay, where erasing a member does not reach. So what a
// person typed about a member is left out of it, and only the reads show it.

/** The payout account as the answer of a change. */
internal fun PayoutAccountResponse.withoutTypedText() = copy(decisionReason = null)

/** The payout as the answer of a change. */
internal fun PayoutResponse.withoutTypedText() = copy(decisionReason = null)

/** The reversal as the answer of a change. */
internal fun ReceiptReversalResponse.withoutTypedText() =
    copy(requestReason = null, decisionReason = null)

/** The answer to who the money belongs to, as the answer of a change. */
internal fun SuspenseResolutionResponse.withoutTypedText() =
    copy(requestReason = null, decisionReason = null)

/** The remittance as the answer of a change. */
internal fun CheckoffRemittanceResponse.withoutTypedText() = copy(decisionReason = null)

/** The approval as the answer of a change. */
internal fun TellerApprovalResponse.withoutTypedText() = copy(decisionReason = null)

/** The carry-forward as the answer of a change. */
internal fun CarryForwardResponse.withoutTypedText() = copy(reason = null)

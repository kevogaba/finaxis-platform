package com.finaxis.platform.accounting

/**
 * Accounting-owned port the module that hosts background jobs calls to run the ledger's detective
 * controls on a schedule (#362).
 *
 * Declared here and triggered from lifecycle for the reason [AccountingDayRollover] is:
 * `AccountingBoundaryRuleTests` forbids `org.jobrunr` anywhere under
 * `com.finaxis.platform.accounting..`, so accounting can host the work but not the trigger.
 *
 * One call proves one bounded window of control accounts across tenants. For each it runs the
 * daily-balance projection's drift proof and opening-chain proof over a bounded date range, and -
 * only if both are clean - the control-account reconciliation, recording its evidence row. A
 * proof that finds the projection unsound records no reconciliation, because evidence read from a
 * balance known to disagree with the journal would be wrong rather than absent. See
 * `docs/operations/accounting-proof-sweep.md`.
 */
fun interface AccountingProofSweep {
    /** Runs one sweep and returns what it found, for the caller's log line and for alerting. */
    fun run(): ProofSweepRun
}

/**
 * What one sweep did, as counts a monitoring rule can alert on (#53).
 *
 * Every control account the sweep considered is in exactly one of [matched], [toleranceMatched],
 * [breaks], [projectionUnsound], [noProvider], [notEligible] or [failed], so the seven add up to
 * [controlAccounts]. [driftRows] and [openingChainBreaks] are the findings behind
 * [projectionUnsound]: how many projection rows disagreed with the journal, and how many did not
 * continue their series. [projectionNotBuilt] cuts across the seven: how many of the accounts
 * belonged to a tenant with no daily-balance projection at all, whose projection proofs therefore
 * checked nothing (#392). It is a signal for #53, not a finding: such an account still reconciles,
 * from the journal, so it does not make [needsAttention] true on its own.
 *
 * @property controlAccounts how many control accounts this run considered.
 * @property matched reconciled and equal.
 * @property toleranceMatched reconciled and `MATCHED` only because the configured tolerance covered
 * a non-zero difference.
 * @property breaks reconciled and unequal: a new `BREAK` evidence row.
 * @property projectionUnsound the projection failed a proof, so no reconciliation was recorded.
 * @property noProvider no module answers for the account's sub-ledger class yet.
 * @property notEligible the tenant is not active or has no business date.
 * @property failed anything else; the cause is in the log by exception class, never its message.
 * @property projectionNotBuilt accounts whose tenant has never built its daily-balance projection.
 */
data class ProofSweepRun(
    val controlAccounts: Int,
    val matched: Int,
    val toleranceMatched: Int,
    val breaks: Int,
    val projectionUnsound: Int,
    val noProvider: Int,
    val notEligible: Int,
    val failed: Int,
    val driftRows: Int,
    val openingChainBreaks: Int,
    val projectionNotBuilt: Int,
) {
    /** Whether anything needs a person: a break, an unsound projection or a failed proof. */
    val needsAttention: Boolean
        get() = breaks + projectionUnsound + failed > 0

    /** Constants. */
    companion object {
        /** A sweep that considered nothing, which is also what a disabled one reports. */
        val NONE = ProofSweepRun(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
    }
}

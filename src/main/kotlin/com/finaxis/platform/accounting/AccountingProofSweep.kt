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
 * balance known to disagree with the journal would be wrong rather than absent. The same call also
 * proves a bounded window of tenants' journals against their lines (#361), the detector for a
 * journal that does not balance, which PostgreSQL does not refuse at commit. Last it proves the
 * daily-balance projection of a bounded window of foreign-currency accounts (#443), whose
 * own-currency figures no control-account proof reaches. See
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
 * The `journal...` counts are the journal half (#361), per tenant rather than per account: every
 * tenant considered is in exactly one of [journalOrganisationsSound], [journalOrganisationsUnsound],
 * [journalOrganisationsNotEligible] or [journalProofsFailed], so the four add up to
 * [journalOrganisations]. [unsoundJournals] is the journals behind [journalOrganisationsUnsound],
 * capped at a hundred per tenant.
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
 * @property journalOrganisations how many tenants' journals this run proved.
 * @property journalOrganisationsSound tenants whose journals in the window all agree with their
 * lines.
 * @property journalOrganisationsUnsound tenants with at least one journal that does not.
 * @property journalOrganisationsNotEligible tenants with no business date, so no window.
 * @property journalProofsFailed tenants whose journal proof threw.
 * @property unsoundJournals journals whose lines disagree with their header (unbalanced included).
 * @property foreignAccounts how many foreign-currency accounts' projections this run proved (#443).
 * @property foreignProjectionSound projections that agreed with the journal and with themselves.
 * @property foreignProjectionUnsound projections that failed a proof; repair with the operator
 * rebuild.
 * @property foreignNotEligible accounts whose tenant is not active or has no business date.
 * @property foreignProofsFailed accounts whose proof threw.
 * @property foreignDriftRows rows behind [foreignProjectionUnsound] the journal contradicted.
 * @property foreignOpeningChainBreaks rows behind it that did not continue their series.
 * @property foreignProjectionNotBuilt accounts whose tenant never built its projection, so the
 * proofs checked nothing; cuts across the four outcomes and, alone, needs no attention.
 * @property numberingCounterUnsound tenants whose `JOURNAL` counter disagrees with their highest
 * entry number, or has no counter row (#450); cuts across the journal outcomes.
 * @property numberingGapOrganisations tenants with a gap in their newest entry numbers (#450).
 * @property numberingGaps the gaps behind [numberingGapOrganisations], capped at a hundred per
 * tenant.
 * @property postingRuleWindowOrganisations tenants with a posting outside the window of the rule
 * version it cites, or citing an unapproved one (#450).
 * @property postingRuleWindowViolations the postings behind [postingRuleWindowOrganisations],
 * capped at a hundred per tenant.
 * @property realisedFxOrganisations tenants with a journal in the window whose realised
 * foreign-exchange line is not what its restated lines declare (#489, ADR 0058).
 * @property realisedFxViolations the journals behind [realisedFxOrganisations], capped at a hundred
 * per tenant.
 * @property yearCloseYears tenants' newest closed fiscal years the zero-balance proof read (#370,
 * ADR 0059): at most one per tenant, none for a tenant with no closed year.
 * @property yearCloseOrganisations tenants whose newest closed year still holds an income or
 * expense balance.
 * @property yearCloseViolations the branch-scope and account balances behind
 * [yearCloseOrganisations], capped at a hundred per tenant.
 * @property interBranchOrganisations tenants with a posting across branches whose `INTER_BRANCH`
 * lines do not net to zero (#519, R5).
 * @property interBranchViolations the postings behind [interBranchOrganisations], capped at a
 * hundred per tenant.
 * @property moduleLedgerOrganisations tenants with a record another module's own proof found to
 * disagree with the ledger (#573).
 * @property moduleLedgerViolations the records behind [moduleLedgerOrganisations], capped at a
 * hundred per tenant and module.
 * @property projectionOrganisations how many tenants with a business date the projection-freshness
 * step measured (#451); every tenant, not a rotation window.
 * @property projectionLaggingOrganisations tenants with a settled journal the daily-balance build
 * has not projected for more than `projection-lag-days`.
 * @property projectionMaxLagDays the largest lag in days over every measured tenant, `0` when no
 * tenant is behind. The one kind that is a number of days, not a count of findings.
 * @property projectionFreshnessFailed `1` when the freshness read threw, else `0`.
 * @property subledgerPositionsUnsound control accounts whose owner stores positions that disagree
 * with its own movements (#557); cuts across the seven outcomes.
 * @property subledgerPositionViolations the positions behind [subledgerPositionsUnsound].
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
    val journalOrganisations: Int = 0,
    val journalOrganisationsSound: Int = 0,
    val journalOrganisationsUnsound: Int = 0,
    val journalOrganisationsNotEligible: Int = 0,
    val journalProofsFailed: Int = 0,
    val unsoundJournals: Int = 0,
    val foreignAccounts: Int = 0,
    val foreignProjectionSound: Int = 0,
    val foreignProjectionUnsound: Int = 0,
    val foreignNotEligible: Int = 0,
    val foreignProofsFailed: Int = 0,
    val foreignDriftRows: Int = 0,
    val foreignOpeningChainBreaks: Int = 0,
    val foreignProjectionNotBuilt: Int = 0,
    val numberingCounterUnsound: Int = 0,
    val numberingGapOrganisations: Int = 0,
    val numberingGaps: Int = 0,
    val postingRuleWindowOrganisations: Int = 0,
    val postingRuleWindowViolations: Int = 0,
    val realisedFxOrganisations: Int = 0,
    val realisedFxViolations: Int = 0,
    val yearCloseYears: Int = 0,
    val yearCloseOrganisations: Int = 0,
    val yearCloseViolations: Int = 0,
    val interBranchOrganisations: Int = 0,
    val interBranchViolations: Int = 0,
    val moduleLedgerOrganisations: Int = 0,
    val moduleLedgerViolations: Int = 0,
    val projectionOrganisations: Int = 0,
    val projectionLaggingOrganisations: Int = 0,
    val projectionMaxLagDays: Int = 0,
    val projectionFreshnessFailed: Int = 0,
    val balanceWatchAccounts: Int = 0,
    val suspenseOverThreshold: Int = 0,
    val clearingOverThreshold: Int = 0,
    val balanceWatchFailed: Int = 0,
    val subledgerPositionsUnsound: Int = 0,
    val subledgerPositionViolations: Int = 0,
) {
    /**
     * Whether anything needs a person: a break, an unsound projection (a control account's or a
     * foreign-currency account's), a journal that disagrees with its lines, a numbering counter or
     * gap, a posting outside its rule version's window, a realised-FX line that disagrees with its
     * journal, a closed year that still holds a profit-and-loss balance, a tenant whose projection
     * is behind, a posting across branches that does not net to zero, a record of another module
     * that disagrees with the ledger, a sub-ledger whose stored positions disagree with its
     * movements, or a failed proof.
     */
    val needsAttention: Boolean
        get() =
            breaks + projectionUnsound + failed + journalOrganisationsUnsound +
                journalProofsFailed + foreignProjectionUnsound + foreignProofsFailed +
                numberingCounterUnsound + numberingGapOrganisations +
                postingRuleWindowOrganisations + realisedFxOrganisations +
                yearCloseOrganisations + interBranchOrganisations + moduleLedgerOrganisations +
                projectionLaggingOrganisations +
                projectionFreshnessFailed + suspenseOverThreshold + clearingOverThreshold +
                balanceWatchFailed + subledgerPositionsUnsound > 0

    /** Constants. */
    companion object {
        /** A sweep that considered nothing, which is also what a disabled one reports. */
        val NONE = ProofSweepRun(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
    }
}

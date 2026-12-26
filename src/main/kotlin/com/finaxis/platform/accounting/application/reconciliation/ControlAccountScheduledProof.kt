package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingTenantLookup
import com.finaxis.platform.accounting.application.balances.DailyBalanceProjectionService
import com.finaxis.platform.accounting.config.AccountingProofSweepProperties
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** How the sweep disposed of one control account. */
enum class ScheduledProofOutcome {
    /** Reconciled, and the two balances were equal. */
    MATCHED,

    /** Reconciled, and `MATCHED` only because the configured tolerance covered a difference. */
    TOLERANCE_MATCHED,

    /** Reconciled, and the two balances differ beyond the tolerance: a new `BREAK` row. */
    BREAK,

    /** The projection failed a proof, so no reconciliation was recorded. */
    PROJECTION_UNSOUND,

    /** No module answers for the account's sub-ledger class yet. */
    NO_PROVIDER,

    /** The tenant is not active, or has no business date. */
    NOT_ELIGIBLE,

    /** The proof threw; see the log. */
    FAILED,
}

/**
 * One account's outcome and the findings behind it.
 *
 * [projectionNotBuilt] is orthogonal to [outcome]: the tenant had no daily-balance projection, so
 * the projection proofs had nothing to check and the account went on to its reconciliation, which
 * then read the balance wholly from the journal (#392). [positionViolations] is orthogonal too: the
 * owner's stored positions that disagree with its own movements (#557), counted whatever the
 * reconciliation, which reads the movements, then finds.
 */
data class ScheduledProof(
    val outcome: ScheduledProofOutcome,
    val driftRows: Int = 0,
    val openingChainBreaks: Int = 0,
    val projectionNotBuilt: Boolean = false,
    val positionViolations: Int = 0,
) {
    /** Constants. */
    companion object {
        /** A proof that threw. */
        val FAILED = ScheduledProof(ScheduledProofOutcome.FAILED)
    }
}

/** How the sweep disposed of one foreign-currency account's projection (#443). */
enum class ForeignProofOutcome {
    /** Both proofs found nothing (or the tenant has no projection yet: see the flag). */
    SOUND,

    /** A proof found drift or a broken opening chain; no evidence is recorded. */
    UNSOUND,

    /** The tenant is not active, or has no business date. */
    NOT_ELIGIBLE,

    /** The proof threw; see the log. */
    FAILED,
}

/**
 * One foreign-currency account's projection proof and what it found.
 *
 * [projectionNotBuilt] is orthogonal to [outcome]: the tenant had no daily-balance projection, so
 * the proofs checked nothing and the account is reported [ForeignProofOutcome.SOUND] with the flag
 * set (#392's rule for control accounts).
 */
data class ForeignProjectionProof(
    val outcome: ForeignProofOutcome,
    val driftRows: Int = 0,
    val openingChainBreaks: Int = 0,
    val projectionNotBuilt: Boolean = false,
) {
    /** Constants. */
    companion object {
        /** A proof that threw. */
        val FAILED = ForeignProjectionProof(ForeignProofOutcome.FAILED)
    }
}

/**
 * One control account's scheduled proof, in one `REPEATABLE READ` transaction (#362).
 *
 * In order: the projection's drift proof and opening-chain proof over a bounded window ending on
 * the tenant's business date, then, **only if both are clean**, the reconciliation. The order is
 * the point. The reconciliation's ledger side leans on `gl_account_daily_balance`; if that
 * disagrees with the journal, the balance is wrong, and a `MATCHED` or `BREAK` row recorded from it
 * would be evidence that is wrong rather than absent, filed where absent evidence would have been
 * noticed (RUL-11). So an unsound projection is reported, with its row counts, and records nothing;
 * the remedy is the operator's `rebuild`, after which the next run reconciles.
 *
 * A separate bean from [ControlAccountProofSweep] because the transaction is this method's, and a
 * method that called its own `@Transactional` sibling would run it without the proxy. Read-only
 * for the proofs and the ledger; the one write is the reconciliation's evidence row, through
 * [ControlAccountReconciliationService.runAsSystem]. Nothing here locks: every read is a snapshot
 * read, so a posting in flight is never waited for and never waits.
 *
 * It calls the two permission-free `...AsSystem` entry points, which `ScheduledProofRuleTests`
 * lets nothing else call.
 */
@Service
class ControlAccountScheduledProof(
    private val projection: DailyBalanceProjectionService,
    private val reconciliation: ControlAccountReconciliationService,
    private val providers: SubledgerProofProviderRegistry,
    private val tenants: AccountingTenantLookup,
    private val businessDates: AccountingBusinessDateLookup,
    private val properties: AccountingProofSweepProperties,
) {
    /** Proves [candidate] and says what became of it. */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    fun prove(candidate: SweepCandidate): ScheduledProof {
        val organisationId = candidate.organisationId
        val businessDate =
            eligibleBusinessDate(organisationId)
                ?: return ScheduledProof(ScheduledProofOutcome.NOT_ELIGIBLE)
        val from = businessDate.minusDays(properties.windowDays - 1L)
        val findings =
            projection.proveAsSystem(organisationId, candidate.accountId, from, businessDate)
        if (!findings.sound) {
            log.warn(
                "Daily-balance projection of control account {} of organisation {} is unsound " +
                    "over {}..{}: {} drift row(s), {} opening-chain break(s); no reconciliation " +
                    "recorded. Repair it with the operator rebuild.",
                candidate.accountId,
                organisationId,
                from,
                businessDate,
                findings.drift.size,
                findings.openingChainBreaks.size,
            )
            return ScheduledProof(
                ScheduledProofOutcome.PROJECTION_UNSOUND,
                findings.drift.size,
                findings.openingChainBreaks.size,
            )
        }
        val proved =
            if (providers.hasProviderFor(candidate.kind)) {
                reconcile(candidate, businessDate)
                    .copy(positionViolations = positionViolations(candidate))
            } else {
                ScheduledProof(ScheduledProofOutcome.NO_PROVIDER)
            }
        return proved.copy(projectionNotBuilt = findings.projectionNotBuilt)
    }

    /**
     * Proves one foreign-currency account's projection, in one `REPEATABLE READ` transaction
     * (#443, ADR 0053 decision 6): the drift proof and the opening-chain proof over the same window
     * as [prove], by the same code, and **nothing else**. A foreign account is never a control
     * account (a control account is functional, ADR 0050 decision 10), so there is no
     * reconciliation to run and no evidence row to write; the proofs read and write nothing.
     * A finding is a `WARN` naming the account, and the remedy is the operator rebuild.
     */
    @Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
    fun proveProjection(candidate: ForeignSweepCandidate): ForeignProjectionProof {
        val organisationId = candidate.organisationId
        val businessDate =
            eligibleBusinessDate(organisationId)
                ?: return ForeignProjectionProof(ForeignProofOutcome.NOT_ELIGIBLE)
        val from = businessDate.minusDays(properties.windowDays - 1L)
        val findings =
            projection.proveAsSystem(organisationId, candidate.accountId, from, businessDate)
        if (!findings.sound) {
            log.warn(
                "Daily-balance projection of foreign-currency account {} of organisation {} is " +
                    "unsound over {}..{}: {} drift row(s), {} opening-chain break(s). Repair it " +
                    "with the operator rebuild.",
                candidate.accountId,
                organisationId,
                from,
                businessDate,
                findings.drift.size,
                findings.openingChainBreaks.size,
            )
            return ForeignProjectionProof(
                ForeignProofOutcome.UNSOUND,
                findings.drift.size,
                findings.openingChainBreaks.size,
            )
        }
        return ForeignProjectionProof(
            ForeignProofOutcome.SOUND,
            projectionNotBuilt = findings.projectionNotBuilt,
        )
    }

    /** The tenant's business date, or null when it cannot transact or has none to prove as of. */
    private fun eligibleBusinessDate(organisationId: UUID): LocalDate? =
        businessDates
            .currentBusinessDate(organisationId)
            ?.businessDate
            ?.takeIf { tenants.isOrganisationPostable(organisationId) }

    /** The owner's stored positions its own movements contradict (#557), logged when any do. */
    private fun positionViolations(candidate: SweepCandidate): Int {
        val violations =
            providers.providerFor(candidate.kind).positionViolations(candidate.organisationId)
        if (violations > 0) {
            log.warn(
                "The {} sub-ledger of organisation {} holds {} position(s) that disagree with " +
                    "their own movements.",
                candidate.kind,
                candidate.organisationId,
                violations,
            )
        }
        return violations
    }

    private fun reconcile(
        candidate: SweepCandidate,
        businessDate: LocalDate,
    ): ScheduledProof {
        val run =
            reconciliation.runAsSystem(candidate.organisationId, candidate.accountId, businessDate)
        return ScheduledProof(
            when {
                run.status == ReconciliationStatus.BREAK -> ScheduledProofOutcome.BREAK
                run.difference.signum() != 0 -> ScheduledProofOutcome.TOLERANCE_MATCHED
                else -> ScheduledProofOutcome.MATCHED
            },
        )
    }

    private companion object {
        val log: Logger = LoggerFactory.getLogger(ControlAccountScheduledProof::class.java)
    }
}

package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.config.AccountingProofSweepProperties
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * One journal the header-versus-lines proof listed: its lines do not agree with its header.
 *
 * The columns of `docs/operations/sql/journal-header-vs-lines.sql`, which an operator runs by hand,
 * so a scheduled finding and a manual one read the same way.
 *
 * @property journalEntryId the journal.
 * @property entryNumber its gapless number in the tenant.
 * @property postingDate its posting date.
 * @property declaredLines `line_count` on the header.
 * @property presentLines the lines stored.
 * @property headerDebit `total_debit_functional`.
 * @property headerCredit `total_credit_functional`.
 * @property linesDebit the sum of the debit lines' functional amounts.
 * @property linesCredit the sum of the credit lines' functional amounts.
 * @property divergentLines lines whose period, posting date, currency pair or branch differs from
 * the header's (`0` while `fk_journal_line_entry_agreement` holds).
 */
data class JournalIntegrityFinding(
    val journalEntryId: UUID,
    val entryNumber: Long,
    val postingDate: LocalDate,
    val declaredLines: Int,
    val presentLines: Int,
    val headerDebit: BigDecimal,
    val headerCredit: BigDecimal,
    val linesDebit: BigDecimal,
    val linesCredit: BigDecimal,
    val divergentLines: Int,
)

/**
 * The journal side of the scheduled sweep (#361): which tenants have a ledger, and which of a
 * tenant's journals disagree with their lines.
 *
 * Deliberately cross-tenant in [organisations] only, like [ControlAccountSweepStore]: the sweep is
 * the platform's own job, and the proof each tenant leads to is tenant-scoped. Permission-free, so
 * `ScheduledProofRuleTests` lets only the sweep's own classes use it.
 */
interface JournalIntegrityStore {
    /** How many tenants have a fiscal calendar, and so may hold journals. */
    fun countOrganisations(): Int

    /**
     * The tenants with a fiscal calendar, in `organisation_id` order (a UUIDv7, so creation order:
     * a new tenant joins at the end and moves no tenant already in a window), skipping [offset],
     * at most [limit].
     */
    fun organisations(
        limit: Int,
        offset: Int,
    ): List<UUID>

    /**
     * The tenant's journals posted from [from] to [to] (inclusive) whose lines do not sum to the
     * header, do not balance, do not number `line_count`, or disagree with the header on a copied
     * column: the operator query `journal-header-vs-lines.sql`, at most [limit] rows, in posting
     * date and entry-number order. Read-only, and an index range scan because of the window.
     */
    fun headerVersusLines(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
        limit: Int,
    ): List<JournalIntegrityFinding>
}

/** How the sweep disposed of one tenant's journals. */
enum class JournalProofOutcome {
    /** Every journal in the window agrees with its lines. */
    SOUND,

    /** At least one journal in the window does not: a finding for a person. */
    UNSOUND,

    /** The tenant has no business date, so there is no window to prove. */
    NOT_ELIGIBLE,

    /** The proof threw; see the log. */
    FAILED,
}

/**
 * One tenant's journal proof.
 *
 * @property outcome what became of the tenant.
 * @property unsoundJournals how many journals the proof listed, capped at
 * [JournalIntegrityScheduledProof.MAX_FINDINGS] per tenant.
 */
data class JournalProof(
    val outcome: JournalProofOutcome,
    val unsoundJournals: Int = 0,
)

/**
 * One tenant's scheduled journal proof (#361), in one read-only `REPEATABLE READ` transaction.
 *
 * Runs the header-versus-lines proof over the sweep's window: the `window-days` of posting dates
 * ending on the tenant's business date. That proof is the detector for what PostgreSQL does not
 * refuse after `V40`: a journal whose lines do not sum to its header or do not balance (`INV-4`,
 * commit-time balance being #361's open decision), an under- or over-count and an empty header
 * (`V13`'s limits), and a line that disagrees with its header while the agreement key was off.
 *
 * What it does not reach is a journal posted before the window, by a backdated posting into an
 * older open period or by a writer outside the posting path. A period close refuses a period whose
 * debits and credits differ (`FiscalPeriodCloseReadinessPolicy`), so such a journal is still caught
 * before its period freezes, though at month end rather than overnight; the operator query covers
 * any range by hand (`docs/operations/journal-integrity-proofs.md`).
 *
 * A tenant with no business date is not eligible: it has never been initialised, so it has no
 * window. Postability is not asked: a suspended tenant's ledger can still be wrong.
 *
 * Nothing here writes or locks. A finding is reported by identifiers and counts only, never
 * amounts or text, because the log is read more widely than the ledger.
 */
@Service
class JournalIntegrityScheduledProof(
    private val store: JournalIntegrityStore,
    private val businessDates: AccountingBusinessDateLookup,
    private val properties: AccountingProofSweepProperties,
) {
    /** Proves [organisationId]'s journals over the sweep's window and says what it found. */
    @Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
    fun prove(organisationId: UUID): JournalProof {
        val businessDate =
            businessDates.currentBusinessDate(organisationId)?.businessDate
                ?: return JournalProof(JournalProofOutcome.NOT_ELIGIBLE)
        val from = businessDate.minusDays(properties.windowDays - 1L)
        val findings = store.headerVersusLines(organisationId, from, businessDate, MAX_FINDINGS)
        if (findings.isEmpty()) {
            return JournalProof(JournalProofOutcome.SOUND)
        }
        log.warn(
            "Journals of organisation {} posted {}..{} disagree with their lines: {}{} " +
                "journal(s), first entry number(s) {}. Do not edit them; see " +
                "journal-integrity-proofs.md.",
            organisationId,
            from,
            businessDate,
            if (findings.size == MAX_FINDINGS) "at least " else "",
            findings.size,
            findings.take(LOGGED_ENTRY_NUMBERS).map { it.entryNumber },
        )
        return JournalProof(JournalProofOutcome.UNSOUND, findings.size)
    }

    /** Bounds. */
    companion object {
        /** The most journals one tenant's proof lists; past it, the count reads "at least". */
        const val MAX_FINDINGS: Int = 100

        /** How many entry numbers the warning names, so an operator knows where to start. */
        private const val LOGGED_ENTRY_NUMBERS = 10

        private val log: Logger =
            LoggerFactory.getLogger(
                JournalIntegrityScheduledProof::class.java,
            )
    }
}

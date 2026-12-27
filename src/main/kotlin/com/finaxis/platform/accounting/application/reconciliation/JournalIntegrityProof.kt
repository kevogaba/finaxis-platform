package com.finaxis.platform.accounting.application.reconciliation

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.ModuleLedgerProof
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
 * A tenant's journal numbering as the counter proof reads it (#450): the highest entry number in
 * use and the `JOURNAL` counter's next value, the two ends of
 * `docs/operations/sql/journal-numbering-counter.sql`.
 *
 * @property highestEntryNumber the highest `entry_number` the tenant holds, `0` when it holds none.
 * @property counterNextValue `reference_sequence.next_value` for the tenant's `JOURNAL` counter,
 * `null` when it has none, in which case its first posting would have nothing to lock.
 */
data class NumberingCounterState(
    val highestEntryNumber: Long,
    val counterNextValue: Long?,
) {
    /** Whether the counter has handed out exactly the numbers in use (`next_value - 1`). */
    val sound: Boolean
        get() = counterNextValue != null && highestEntryNumber == counterNextValue - 1
}

/**
 * Where a tenant's entry numbers stopped being consecutive, one row of
 * `docs/operations/sql/journal-numbering-gaps.sql`.
 *
 * @property firstEntryAfterGap the first number present after the gap.
 * @property expectedEntryNumber the first number that is missing.
 * @property missingNumbers how many numbers are missing before [firstEntryAfterGap].
 */
data class NumberingGap(
    val firstEntryAfterGap: Long,
    val expectedEntryNumber: Long,
    val missingNumbers: Long,
)

/**
 * A posting whose posting date lies outside the window of the rule version it cites, or which
 * cites a version that is not approved: one row of
 * `docs/operations/sql/posting-rule-version-window.sql` (#365), found through its journal.
 *
 * @property postingRequestId the posting.
 * @property entryNumber the number of the journal it produced.
 * @property postingDate the posting's date.
 * @property postingRuleVersionId the version it cites.
 * @property versionStatus that version's status.
 */
data class PostingRuleWindowFinding(
    val postingRequestId: UUID,
    val entryNumber: Long,
    val postingDate: LocalDate,
    val postingRuleVersionId: UUID,
    val versionStatus: String,
)

/**
 * A journal whose realised foreign-exchange line is not what its restated lines declare: one row
 * of `docs/operations/sql/journal-realised-fx.sql` (#489, ADR 0058).
 *
 * @property journalEntryId the journal.
 * @property entryNumber its gapless number in the tenant.
 * @property entryType its entry type; a `REVERSAL` is judged against the journal it reverses.
 * @property postingDate its posting date.
 * @property expectedNet the realised account's net the restated lines require (credit minus debit).
 * @property actualNet the net the journal holds on the realised account.
 */
data class RealisedFxFinding(
    val journalEntryId: UUID,
    val entryNumber: Long,
    val entryType: String,
    val postingDate: LocalDate,
    val expectedNet: BigDecimal,
    val actualNet: BigDecimal,
)

/**
 * A posting across branches whose `INTER_BRANCH` lines do not net to zero: one row of
 * `docs/operations/sql/inter-branch-net-zero.sql` (#519, R5), in the request's own scope.
 *
 * @property postingRequestId the request.
 * @property primaryEntryNumber the number of its primary journal, the lowest it wrote.
 * @property net debits less credits on the `INTER_BRANCH` account, in the functional currency.
 * Never logged.
 */
data class InterBranchFinding(
    val postingRequestId: UUID,
    val primaryEntryNumber: Long,
    val net: BigDecimal,
)

/**
 * One income or expense balance a closed fiscal year still holds: one row of
 * `docs/operations/sql/fiscal-year-close-zero-pnl.sql` (#370, ADR 0059).
 *
 * @property branchId the branch scope, `null` for head office.
 * @property glAccountId the account.
 * @property accountCode its code.
 * @property accountClass `INCOME` or `EXPENSE`.
 * @property signedBalance debits positive, credits negative, in the functional currency, up to the
 * year's last day. Never logged.
 */
data class YearCloseFinding(
    val branchId: UUID?,
    val glAccountId: UUID,
    val accountCode: String,
    val accountClass: String,
    val signedBalance: BigDecimal,
)

/**
 * What the zero-balance proof found for a tenant's newest closed fiscal year.
 *
 * @property fiscalYearId the year proven.
 * @property endDate its last day.
 * @property findings the balances that survive the close, at most the requested limit.
 */
data class YearCloseResidue(
    val fiscalYearId: UUID,
    val endDate: LocalDate,
    val findings: List<YearCloseFinding>,
)

/**
 * The journal side of the scheduled sweep (#361): which tenants have a ledger, and which of a
 * tenant's journals disagree with their lines.
 *
 * Deliberately cross-tenant in [organisations] only, like [ControlAccountSweepStore]: the sweep is
 * the platform's own job, and the proof each tenant leads to is tenant-scoped. Permission-free, so
 * `ScheduledProofRuleTests` lets only the sweep's own classes use it.
 */
@Suppress("TooManyFunctions") // One method per read of the proof, as the other stores.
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

    /**
     * The tenant's highest entry number and `JOURNAL` counter (#450): two reads of one snapshot,
     * each a single index probe (the highest number is a backward index-only scan of
     * `uq_journal_entry_number`), so neither grows with the ledger.
     */
    fun numberingCounter(organisationId: UUID): NumberingCounterState

    /**
     * The places the tenant's entry numbers in `[fromEntryNumber, toEntryNumber]` (inclusive) stop
     * being consecutive, at most [limit]: `journal-numbering-gaps.sql`. A window is judged against
     * its own first number, and it is a range of `uq_journal_entry_number`, already in order.
     */
    fun numberingGaps(
        organisationId: UUID,
        fromEntryNumber: Long,
        toEntryNumber: Long,
        limit: Int,
    ): List<NumberingGap>

    /**
     * The tenant's postings whose journal was posted from [from] to [to] (inclusive) and whose
     * posting date is outside the window of the rule version they cite, or which cite a version
     * that is not approved, at most [limit], in posting-date order (#450).
     *
     * The operator query `posting-rule-version-window.sql` ranges over `posting_request` by date,
     * which has no date index, so it reads the tenant's whole history; this one ranges over
     * `idx_journal_entry_posting_date` and reaches the posting through its key, so it is bounded
     * by the window.
     */
    fun postingRuleWindowViolations(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
        limit: Int,
    ): List<PostingRuleWindowFinding>

    /**
     * The tenant's journals posted from [from] to [to] (inclusive) whose net on the `FX_REALISED`
     * account is not what their restated lines declare, at most [limit], in posting-date and
     * entry-number order: `journal-realised-fx.sql` (#489, ADR 0058). A range of
     * `idx_journal_entry_posting_date`, so bounded by the window.
     */
    fun realisedFxViolations(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
        limit: Int,
    ): List<RealisedFxFinding>

    /**
     * The zero-balance proof of the tenant's newest fiscal year whose final period is `CLOSED` or
     * `LOCKED`: every branch scope and income or expense account with a non-zero balance at the
     * year's last day, at most [limit] (`fiscal-year-close-zero-pnl.sql`, #370, ADR 0059). `null`
     * when the tenant has no such year. It reads the tenant's income and expense lines to the
     * year's end, so it is bounded by the tenant and by one year, not by a date window.
     */
    fun yearCloseResidue(
        organisationId: UUID,
        limit: Int,
    ): YearCloseResidue?

    /**
     * The postings across branches posted from [from] to [to] (inclusive) whose `INTER_BRANCH`
     * lines do not net to zero, at most [limit], in entry-number order: the request part of
     * `inter-branch-net-zero.sql` (#519, R5). A range of `idx_journal_entry_posting_date`; the
     * tenant-wide total is the close guard's, not this read's.
     */
    fun interBranchViolations(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
        limit: Int,
    ): List<InterBranchFinding>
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
 * [outcome] is the header-versus-lines proof's alone (#361); the numbering and posting-rule window
 * proofs (#450) run in the same transaction and report beside it, so a tenant whose numbering is
 * broken but whose journals balance is still `SOUND` there.
 *
 * @property outcome what became of the tenant.
 * @property unsoundJournals how many journals the proof listed, capped at
 * [JournalIntegrityScheduledProof.MAX_FINDINGS] per tenant.
 * @property numberingCounterUnsound the `JOURNAL` counter disagrees with the highest entry number,
 * or does not exist.
 * @property numberingGaps the places the newest entry numbers stop being consecutive, capped at
 * [JournalIntegrityScheduledProof.MAX_FINDINGS].
 * @property postingRuleWindowViolations the postings outside their rule version's window, capped
 * at [JournalIntegrityScheduledProof.MAX_FINDINGS].
 * @property moduleLedgerViolations what the other modules' own proofs found, capped the same way
 * for each module.
 */
data class JournalProof(
    val outcome: JournalProofOutcome,
    val unsoundJournals: Int = 0,
    val numberingCounterUnsound: Boolean = false,
    val numberingGaps: Int = 0,
    val postingRuleWindowViolations: Int = 0,
    val realisedFxViolations: Int = 0,
    val yearCloseProven: Boolean = false,
    val yearCloseViolations: Int = 0,
    val interBranchViolations: Int = 0,
    val moduleLedgerViolations: Int = 0,
)

/**
 * One tenant's scheduled journal proof (#361, #450), in one read-only `REPEATABLE READ`
 * transaction.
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
 * The numbering proofs (#450) are bounded without a date window. The counter proof compares the
 * highest entry number with the `JOURNAL` counter (two index probes); the gap proof reads the
 * newest `numbering-window-entries` numbers. What the operator query's whole-sequence
 * `count(*) = max(entry_number)` adds, a number missing far back, is not read: it is O(journals) a
 * tenant a day, and nothing the application role may do removes a journal. The posting-rule
 * window proof covers the same posting dates as the header proof.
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
    private val moduleProofs: List<ModuleLedgerProof> = emptyList(),
) {
    /**
     * Proves [organisationId]'s journals over the sweep's window and says what it found: the
     * header-versus-lines proof (#361), the numbering counter and gap proofs and the posting-rule
     * window proof (#450). All four are read-only reads of one snapshot.
     */
    @Transactional(isolation = Isolation.REPEATABLE_READ, readOnly = true)
    fun prove(organisationId: UUID): JournalProof {
        val businessDate =
            businessDates.currentBusinessDate(organisationId)?.businessDate
                ?: return JournalProof(JournalProofOutcome.NOT_ELIGIBLE)
        val from = businessDate.minusDays(properties.windowDays - 1L)
        val findings = store.headerVersusLines(organisationId, from, businessDate, MAX_FINDINGS)
        if (findings.isNotEmpty()) {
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
        }
        val counter = store.numberingCounter(organisationId)
        val gaps = numberingGaps(organisationId, counter)
        val violations =
            store.postingRuleWindowViolations(organisationId, from, businessDate, MAX_FINDINGS)
        warnNumbering(organisationId, counter, gaps)
        warnRuleWindow(organisationId, from, businessDate, violations)
        val realised =
            store.realisedFxViolations(organisationId, from, businessDate, MAX_FINDINGS)
        warnRealisedFx(organisationId, from, businessDate, realised)
        val yearClose = store.yearCloseResidue(organisationId, MAX_FINDINGS)
        warnYearClose(organisationId, yearClose)
        val interBranch =
            store.interBranchViolations(organisationId, from, businessDate, MAX_FINDINGS)
        warnInterBranch(organisationId, from, businessDate, interBranch)
        return JournalProof(
            outcome =
                if (findings.isEmpty()) JournalProofOutcome.SOUND else JournalProofOutcome.UNSOUND,
            unsoundJournals = findings.size,
            numberingCounterUnsound = !counter.sound,
            numberingGaps = gaps.size,
            postingRuleWindowViolations = violations.size,
            realisedFxViolations = realised.size,
            yearCloseProven = yearClose != null,
            yearCloseViolations = yearClose?.findings?.size ?: 0,
            interBranchViolations = interBranch.size,
            moduleLedgerViolations = proveModules(organisationId, from, businessDate),
        )
    }

    /** Asks each module what of its own disagrees with the ledger (#573). */
    private fun proveModules(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
    ): Int =
        moduleProofs.sumOf { proof ->
            val found = proof.violations(organisationId, from, to, MAX_FINDINGS)
            if (found > 0) {
                log.warn(
                    "Records of module {} of organisation {} dated {}..{} disagree with the " +
                        "ledger: {}{}. Do not edit a journal; see journal-integrity-proofs.md.",
                    proof.sourceModule,
                    organisationId,
                    from,
                    to,
                    if (found == MAX_FINDINGS) "at least " else "",
                    found,
                )
            }
            found
        }

    /** Names the first entry numbers of the requests whose branches do not net; never an amount. */
    private fun warnInterBranch(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
        findings: List<InterBranchFinding>,
    ) {
        if (findings.isNotEmpty()) {
            log.warn(
                "Postings across branches of organisation {} posted {}..{} do not net to zero " +
                    "on the INTER_BRANCH account: {}{} request(s), first primary entry " +
                    "number(s) {}. Do not edit them; see journal-integrity-proofs.md.",
                organisationId,
                from,
                to,
                if (findings.size == MAX_FINDINGS) "at least " else "",
                findings.size,
                findings.take(LOGGED_ENTRY_NUMBERS).map { it.primaryEntryNumber },
            )
        }
    }

    private fun warnRealisedFx(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
        findings: List<RealisedFxFinding>,
    ) {
        if (findings.isNotEmpty()) {
            log.warn(
                "Journals of organisation {} posted {}..{} hold a realised foreign-exchange line " +
                    "that disagrees with their restated lines: {}{} journal(s), first entry " +
                    "number(s) {}. Do not edit them; see journal-integrity-proofs.md.",
                organisationId,
                from,
                to,
                if (findings.size == MAX_FINDINGS) "at least " else "",
                findings.size,
                findings.take(LOGGED_ENTRY_NUMBERS).map { it.entryNumber },
            )
        }
    }

    private fun warnYearClose(
        organisationId: UUID,
        residue: YearCloseResidue?,
    ) {
        if (residue != null && residue.findings.isNotEmpty()) {
            log.warn(
                "Closed fiscal year {} (ending {}) of organisation {} still holds an income or " +
                    "expense balance in {}{} account scope(s). Do not edit journals; see " +
                    "journal-integrity-proofs.md.",
                residue.fiscalYearId,
                residue.endDate,
                organisationId,
                if (residue.findings.size == MAX_FINDINGS) "at least " else "",
                residue.findings.size,
            )
        }
    }

    /** The gaps in the newest `numbering-window-entries` numbers, none when the tenant has none. */
    private fun numberingGaps(
        organisationId: UUID,
        counter: NumberingCounterState,
    ): List<NumberingGap> {
        val highest = counter.highestEntryNumber
        if (highest == 0L) {
            return emptyList()
        }
        val first = maxOf(1L, highest - properties.numberingWindowEntries + 1L)
        return store.numberingGaps(organisationId, first, highest, MAX_FINDINGS)
    }

    private fun warnNumbering(
        organisationId: UUID,
        counter: NumberingCounterState,
        gaps: List<NumberingGap>,
    ) {
        if (!counter.sound) {
            log.warn(
                "Journal numbering counter of organisation {} disagrees with its journals: " +
                    "highest entry number {}, counter {}. Do not edit the counter; see " +
                    "journal-integrity-proofs.md.",
                organisationId,
                counter.highestEntryNumber,
                counter.counterNextValue ?: "missing",
            )
        }
        if (gaps.isNotEmpty()) {
            log.warn(
                "Journal numbers of organisation {} are not consecutive: {}{} gap(s), first " +
                    "entry number(s) after a gap {}. Do not renumber; see " +
                    "journal-integrity-proofs.md.",
                organisationId,
                if (gaps.size == MAX_FINDINGS) "at least " else "",
                gaps.size,
                gaps.take(LOGGED_ENTRY_NUMBERS).map { it.firstEntryAfterGap },
            )
        }
    }

    private fun warnRuleWindow(
        organisationId: UUID,
        from: LocalDate,
        to: LocalDate,
        violations: List<PostingRuleWindowFinding>,
    ) {
        if (violations.isNotEmpty()) {
            log.warn(
                "Postings of organisation {} posted {}..{} lie outside the window of the rule " +
                    "version they cite: {}{} posting(s), first entry number(s) {}. See " +
                    "journal-integrity-proofs.md.",
                organisationId,
                from,
                to,
                if (violations.size == MAX_FINDINGS) "at least " else "",
                violations.size,
                violations.take(LOGGED_ENTRY_NUMBERS).map { it.entryNumber },
            )
        }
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

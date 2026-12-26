package com.finaxis.platform.accounting.application.manual

import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.domain.ManualJournal
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.accounting.domain.ManualJournalStatus
import com.finaxis.platform.accounting.domain.ManualJournalTransition
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** The source type of the posting request a manual journal's approval makes. */
const val MANUAL_JOURNAL_SOURCE_TYPE = "MANUAL_JOURNAL"

/** A manual journal before the database has given it an identity; always created as `DRAFT`. */
data class NewManualJournal(
    val organisationId: UUID,
    val branchId: UUID?,
    val title: String,
    val externalReference: String?,
    val narrative: String,
    val transactionDate: LocalDate?,
    val valueDate: LocalDate?,
    val postingDate: LocalDate?,
    val actorId: UUID,
)

/**
 * The editable content of a draft: header fields and the whole line set.
 *
 * [externalReference] has no default. A document number that a caller can silently omit is a
 * document number that is missing from half the drafts for no recorded reason, which is the
 * situation issue #92 exists to end; a caller with nothing to cite passes `null` and says so.
 */
data class ManualJournalDraftContent(
    val title: String,
    val externalReference: String?,
    val narrative: String,
    val branchId: UUID?,
    val transactionDate: LocalDate?,
    val valueDate: LocalDate?,
    val postingDate: LocalDate?,
    val lines: List<ManualJournalLine>,
)

/**
 * One version of a manual-journal draft that an amendment replaced, as `manual_journal_revision`
 * holds it (#387): every field an amendment can change, as it stood before the amendment.
 *
 * [revisionNumber] is `1` for the version the first amendment replaced; [replacedRowVersion] is the
 * draft's row version at that moment, the value the `journal.amend_manual` audit row names as
 * `amendedFromRowVersion`. [amendedBy] and [amendedAt] are who replaced it and when. The free text
 * here (title, narrative, reference, line narratives) is kept on this accounting table and never on
 * the audit row (#366). [accountNames] is not part of the stored version: the service adds the
 * code and present name of each account its lines name.
 */
data class ManualJournalRevision(
    val organisationId: UUID,
    val journalId: UUID,
    val revisionNumber: Int,
    val replacedRowVersion: Long,
    val title: String,
    val externalReference: String?,
    val narrative: String,
    val branchId: UUID?,
    val transactionDate: LocalDate?,
    val valueDate: LocalDate?,
    val postingDate: LocalDate?,
    val lines: List<ManualJournalLine>,
    val amendedBy: UUID,
    val amendedAt: Instant,
    val accountNames: Map<UUID, GlAccountName> = emptyMap(),
)

/**
 * Persistence port over `manual_journal`, `manual_journal_line` and their transition log's read.
 *
 * Every method is organisation-scoped by parameter. Line writes are only legal while the header is
 * `DRAFT`; the service enforces that under the header's row lock, which [lockForStateChange] takes.
 */
interface ManualJournalStore {
    /** Finds one manual journal within a tenant, or null. */
    fun find(
        organisationId: UUID,
        journalId: UUID,
    ): ManualJournal?

    /** Takes an exclusive row lock on the header and returns it as read under that lock. */
    fun lockForStateChange(
        organisationId: UUID,
        journalId: UUID,
    ): ManualJournal?

    /** Inserts a draft header and returns it with its generated id. */
    fun create(journal: NewManualJournal): ManualJournal

    /** Replaces a draft's header fields; false when the row version moved or it is not a draft. */
    fun updateDraft(
        organisationId: UUID,
        journalId: UUID,
        content: ManualJournalDraftContent,
        expectedRowVersion: Long,
        actorId: UUID,
    ): Boolean

    // Port signature shared with the persistence adapter; a parameter object is a separate change.

    /**
     * Moves the status, and on `POSTED` records the journal the approval produced, as a
     * compare-and-set on [from].
     */
    @Suppress("LongParameterList")
    fun updateStatus(
        organisationId: UUID,
        journalId: UUID,
        from: ManualJournalStatus,
        to: ManualJournalStatus,
        reason: String?,
        journalEntryId: UUID?,
        actorId: UUID,
    ): Boolean

    /** The lines of one manual journal in line order. */
    fun findLines(
        organisationId: UUID,
        journalId: UUID,
    ): List<ManualJournalLine>

    /** Replaces every line of a draft in one delete-and-insert pair. */
    fun replaceLines(
        organisationId: UUID,
        journalId: UUID,
        lines: List<ManualJournalLine>,
        actorId: UUID,
    )
}

/** The paged listing of a tenant's manual journals, for the operator's read (#52). */
interface ManualJournalListing {
    /**
     * One keyset page of the tenant's manual journals, newest first: those whose id sorts below
     * [beforeId] (the first page when null) that match [filter]. The id is the time-ordered
     * `uuidv7` primary key, unique within the tenant (`uq_manual_journal_organisation_id`).
     * Bounded by [limit].
     */
    fun list(
        organisationId: UUID,
        filter: ManualJournalFilter,
        beforeId: UUID?,
        limit: Int,
    ): List<ManualJournal>
}

/**
 * Which manual journals a page keeps; a null filter keeps every one, and the ones given combine.
 * [fromDate] and [toDate] bound `posting_date`, inclusive, so either excludes a draft that has
 * none. [search] keeps the journals whose title contains it or whose external reference starts
 * with it, ignoring case; `%` and `_` in it are ordinary characters.
 */
data class ManualJournalFilter(
    val status: ManualJournalStatus? = null,
    val fromDate: LocalDate? = null,
    val toDate: LocalDate? = null,
    val branchId: UUID? = null,
    val search: String? = null,
)

/**
 * Persistence port over `manual_journal_revision` (#387), append-only (`V43` grants the application
 * `SELECT, INSERT`). Every method is organisation-scoped and every read bounded.
 */
interface ManualJournalRevisionStore {
    /**
     * Appends [replaced] and its [lines] as the draft's next revision and returns its number; the
     * caller holds the header's row lock, which is what makes "one more than the highest" safe.
     */
    fun recordRevision(
        replaced: ManualJournal,
        lines: List<ManualJournalLine>,
        actorId: UUID,
    ): Int

    /** One page of a draft's replaced versions, oldest first. */
    fun findRevisions(
        organisationId: UUID,
        journalId: UUID,
        offset: Long,
        limit: Int,
    ): List<ManualJournalRevision>

    /** How many versions of the draft amendments have replaced. */
    fun countRevisions(
        organisationId: UUID,
        journalId: UUID,
    ): Long
}

/** Who performed a given transition on a manual journal last, from its transition log. */
interface ManualJournalMakerResolver {
    /** The actor of the most recent [transition] on the journal, or null when it never happened. */
    fun lastActorFor(
        organisationId: UUID,
        journalId: UUID,
        transition: ManualJournalTransition,
    ): UUID?
}

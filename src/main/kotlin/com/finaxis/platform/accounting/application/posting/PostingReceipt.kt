package com.finaxis.platform.accounting.application.posting

import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Proof that a posting was recorded, returned to the calling product module inside the same
 * transaction. Carries identifiers only, never persistence types, so a caller cannot reach back
 * into accounting state through it.
 *
 * [replayed] is true when this call recorded nothing: the source reference was already posted with
 * the same fingerprint, and the receipt is the original journal's (`INV-7`). Every other field is
 * then identical to the first call's. It exists for the product's half of the unit of work, which
 * accounting cannot make exactly-once on its own: a client retry runs the product's lambda again in
 * a fresh transaction, and a product mutation that is not conditional - on its own durable source
 * reference, or on `!replayed` - moves the sub-ledger a second time for one journal (#357). See
 * [PostingTransactions].
 */
data class PostingReceipt(
    val postingRequestId: UUID,
    val journalEntryId: UUID,
    val journalReference: String,
    val businessDate: LocalDate,
    val postedAt: Instant,
    val lineCount: Int,
    val replayed: Boolean,
    /**
     * Every journal the request wrote, primary first (#519, ADR 0061 D3). A single-branch posting
     * has exactly one. [journalEntryId], [journalReference] and [businessDate] describe the
     * primary.
     */
    val journals: List<ReceiptJournal>,
)

/**
 * One journal a posting wrote: its id, its entry number and the branch it belongs to, null for the
 * origin's head office. Identifiers only, as [PostingReceipt] itself.
 */
data class ReceiptJournal(
    val journalEntryId: UUID,
    val entryNumber: Long,
    val branchId: UUID?,
)

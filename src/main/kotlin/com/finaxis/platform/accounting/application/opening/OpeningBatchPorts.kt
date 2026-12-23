package com.finaxis.platform.accounting.application.opening

import com.finaxis.platform.accounting.domain.OpeningBatch
import com.finaxis.platform.accounting.domain.OpeningBatchStatus
import com.finaxis.platform.accounting.domain.OpeningLine
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** A new opening-balance batch in `DRAFT`, before the database names it (ADR 0061 D4). */
data class NewOpeningBatch(
    val organisationId: UUID,
    val openingDate: LocalDate,
    val description: String?,
    val functionalCurrencyCode: String,
    val createdBy: UUID,
)

/** The totals of a batch's lines: how many there are and the functional debit and credit. */
data class OpeningTotals(
    val lineCount: Long,
    val totalDebit: BigDecimal,
    val totalCredit: BigDecimal,
)

/**
 * Persistence of the batch header (#520). Every method is tenant-scoped by parameter. [lock] is
 * `FOR UPDATE`: the lock every batch act takes before it reads the status it decides on.
 *
 * Eight functions, at the ceiling Detekt allows for an interface.
 */
interface OpeningBatchStore {
    /** Inserts a draft. A second open batch for the tenant is refused by the unique index. */
    fun create(batch: NewOpeningBatch): OpeningBatch

    /** The batch in [organisationId], or null. */
    fun find(
        organisationId: UUID,
        batchId: UUID,
    ): OpeningBatch?

    /** The batch under a `FOR UPDATE` lock, or null. */
    fun lock(
        organisationId: UUID,
        batchId: UUID,
    ): OpeningBatch?

    /** One page of batches, newest first, optionally of one [status]. */
    fun list(
        organisationId: UUID,
        status: OpeningBatchStatus?,
        offset: Long,
        limit: Int,
    ): List<OpeningBatch>

    /** The number of batches [list] would page through. */
    fun count(
        organisationId: UUID,
        status: OpeningBatchStatus?,
    ): Long

    /**
     * Writes the mutable state of [batch] if its stored row version is the one it carries, and
     * bumps the version. False when the row changed first: the caller refuses with a conflict.
     */
    fun update(
        batch: OpeningBatch,
        actorId: UUID,
    ): Boolean
}

/**
 * Persistence of the batch's lines (#520, R6). A line is complete when it is written: rate and
 * functional amount are stored with it, never derived later.
 */
interface OpeningLineStore {
    /** Every line of the batch, by line number. */
    fun linesOf(
        organisationId: UUID,
        batchId: UUID,
    ): List<OpeningLine>

    /** One page of the batch's lines, by line number. */
    fun page(
        organisationId: UUID,
        batchId: UUID,
        offset: Long,
        limit: Int,
    ): List<OpeningLine>

    /** The batch's line count and functional totals, read in one statement. */
    fun totals(
        organisationId: UUID,
        batchId: UUID,
    ): OpeningTotals

    /**
     * Replaces the batch's lines wholesale: a draft's lines are rewritten together, never edited
     * one at a time. Inserted in batches of 500.
     */
    fun replace(
        organisationId: UUID,
        batchId: UUID,
        lines: List<OpeningLine>,
        actorId: UUID,
    )
}

package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.application.JournalActors
import com.finaxis.platform.accounting.application.ledger.JournalEntryView
import com.finaxis.platform.accounting.application.ledger.JournalLineView
import com.finaxis.platform.accounting.application.ledger.PostedJournal
import com.finaxis.platform.accounting.application.ledger.PostingLineage
import com.finaxis.platform.accounting.application.ledger.PostingRequestView
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.PostingRequestStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.common.web.api.toResponse
import io.swagger.v3.oas.annotations.media.Schema
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

private const val AMOUNT_EXAMPLE = "1000.000000"

/**
 * Request payload of a reversal. The reason is optional on the wire because the service owns
 * that a reversal requires one, records a missing or over-long one as a `DENIED` audit row (#389)
 * and bounds its length, so the body carries no constraint that would answer first or
 * differently. The actor and organisation are the caller's, never the body's.
 */
data class ReverseJournalRequest(
    @field:Schema(description = "Why the journal is reversed; required, at most 500 characters.")
    val reason: String? = null,
    @field:Schema(
        nullable = true,
        example = "15-01-2027",
        description =
            "dd-MM-yyyy. Absent: the tenant's business date. Never before the journal's own " +
                "date; a date before the business date needs `journal.post_prior_period`.",
    )
    val postingDate: LocalDate? = null,
)

/**
 * One line of a posted journal. Every amount is a plain decimal string, exactly as stored and
 * never rescaled, so no client's float parser can round it. A line is in its account's currency,
 * which may differ from the journal's: [amount] and [currencyCode] are that currency,
 * [functionalAmount] and [functionalCurrencyCode] the tenant's, and [functionalPerUnitRate]
 * converts one to the other: functional units per one unit of [currencyCode], the name and the
 * direction of the manual-journal line, the posting-rule fact and the posting-rule leg, so
 * `1 USD = 129.5 KES` is `"129.5"` everywhere. It is `1` on a line in the functional currency.
 */
data class JournalLineResponse(
    val lineNumber: Int,
    val accountId: UUID,
    @field:Schema(description = "The account's code.", example = "1000")
    val accountCode: String,
    @field:Schema(description = "The account's present name.", example = "Cash at bank")
    val accountName: String,
    val side: PostingSide,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val amount: String,
    val currencyCode: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val functionalAmount: String,
    val functionalCurrencyCode: String,
    @field:Schema(type = "string", example = "129.5000000000")
    val functionalPerUnitRate: String,
    val narrative: String?,
    val subledgerReference: String?,
    @field:Schema(description = "The module that owns the position the line moved.")
    val sourceModule: String,
)

/** A posted journal without its lines, as the search carries it. */
data class JournalSummaryResponse(
    val id: UUID,
    @field:Schema(description = "The gapless entry number, a decimal string.", example = "42")
    val entryNumber: String,
    val entryType: JournalEntryType,
    val branchId: UUID?,
    val fiscalPeriodId: UUID,
    val postingDate: LocalDate,
    val businessDate: LocalDate,
    @field:Schema(description = "The posting's settlement currency.")
    val currencyCode: String,
    val functionalCurrencyCode: String,
    @field:Schema(
        type = "string",
        example = AMOUNT_EXAMPLE,
        description = "What the debit lines sum to, which the credit lines equal, functional.",
    )
    val totalFunctionalAmount: String,
    val lineCount: Int,
    val narrative: String?,
    val reversesJournalEntryId: UUID?,
    val postedAt: OffsetDateTime,
    @field:Schema(description = POSTED_BY)
    val postedBy: ActorRefResponse?,
    @field:Schema(description = PREPARED_BY)
    val preparedBy: ActorRefResponse?,
    @field:Schema(description = MANUAL_SUBMITTED_BY)
    val submittedBy: ActorRefResponse?,
)

/** A posted journal with its lines and, when there is one, the reversal that cancelled it. */
data class JournalResponse(
    val id: UUID,
    val entryNumber: String,
    val entryType: JournalEntryType,
    val branchId: UUID?,
    val fiscalPeriodId: UUID,
    val postingDate: LocalDate,
    val businessDate: LocalDate,
    val currencyCode: String,
    val functionalCurrencyCode: String,
    @field:Schema(type = "string", example = AMOUNT_EXAMPLE)
    val totalFunctionalAmount: String,
    val lineCount: Int,
    val narrative: String?,
    val reversesJournalEntryId: UUID?,
    val reversedByJournalEntryId: UUID?,
    val postedAt: OffsetDateTime,
    @field:Schema(description = POSTED_BY)
    val postedBy: ActorRefResponse?,
    @field:Schema(description = PREPARED_BY)
    val preparedBy: ActorRefResponse?,
    @field:Schema(description = MANUAL_SUBMITTED_BY)
    val submittedBy: ActorRefResponse?,
    val lines: List<JournalLineResponse>,
    @field:Schema(
        description =
            "Every journal its posting wrote, this one included, the primary first: more than " +
                "one for a posting across branches, which is reversed whole. Only those the " +
                "caller may see. Null on the answer of a reversal.",
    )
    val postingJournals: List<PostedJournalResponse>? = null,
    @field:Schema(
        description =
            "The product module that alone reverses this journal, with its own balance; null " +
                "when `journal.reverse` corrects it. Null on the answer of a reversal.",
        example = "shares",
    )
    val reversedOnlyBy: String? = null,
)

/**
 * The reversal an act wrote, and whether it was a retry of one already written. [reversal] is the
 * primary's reversal and [reversedJournalEntryId] the primary journal, whichever journal of a
 * posting across branches the caller named (#519). [journals] lists every journal the reversal
 * wrote, primary first: a caller restricted to one branch sees the ids of the others here only,
 * and reaching this response needs tenant-wide `journal.reverse`.
 */
data class JournalReversalResponse(
    val reversal: JournalResponse,
    val reversedJournalEntryId: UUID,
    @field:Schema(description = "True when the reversal already existed and nothing was written.")
    val replayed: Boolean,
    val journals: List<PostedJournalResponse>,
)

/** One journal a posting or a group reversal wrote: its id, number and branch (null: origin). */
data class PostedJournalResponse(
    val journalEntryId: UUID,
    @field:Schema(type = "string", example = "1042", description = "The entry number, as text.")
    val entryNumber: String,
    val branchId: UUID?,
)

/** The journal as a reference to it. */
fun JournalEntryView.toPostedResponse() =
    PostedJournalResponse(
        journalEntryId = id,
        entryNumber = entryNumber.toString(),
        branchId = branchId,
    )

/**
 * The posting request a journal came from, allow-listed field by field: its source identity and
 * where it got to. The request fingerprint, the facts and the request's correlation identifiers
 * are never exposed.
 */
data class PostingRequestResponse(
    val id: UUID,
    val sourceModule: String,
    val sourceEntityType: String,
    val sourceEntityId: UUID,
    val sourceReference: String,
    val eventCode: String,
    val status: PostingRequestStatus,
    val postingRuleVersionId: UUID?,
    val correctsPostingRequestId: UUID?,
    val postingDate: LocalDate,
    val businessDate: LocalDate,
    val postedAt: OffsetDateTime?,
)

/**
 * A journal's lineage in both directions: the request that caused it, the journal and its lines,
 * and what happened since (the reversal that cancelled it, the request that replaced it).
 */
data class JournalLineageResponse(
    val postingRequest: PostingRequestResponse,
    val journal: JournalResponse?,
    val reversedByJournalEntryId: UUID?,
    val correctedByPostingRequestId: UUID?,
)

/** Projects a journal header onto its summary representation. */
fun JournalEntryView.toSummaryResponse(actors: JournalActors?): JournalSummaryResponse =
    JournalSummaryResponse(
        id = id,
        entryNumber = entryNumber.toString(),
        entryType = entryType,
        branchId = branchId,
        fiscalPeriodId = fiscalPeriodId,
        postingDate = postingDate,
        businessDate = businessDate,
        currencyCode = currencyCode,
        functionalCurrencyCode = functionalCurrencyCode,
        totalFunctionalAmount = totalDebitFunctional.toPlainString(),
        lineCount = lineCount,
        narrative = narrative,
        reversesJournalEntryId = reversesJournalEntryId,
        postedAt = postedAt.atOffset(ZoneOffset.UTC),
        postedBy = actors?.postedBy.toResponse(),
        preparedBy = actors?.preparedBy.toResponse(),
        submittedBy = actors?.submittedBy.toResponse(),
    )

/** Projects a posted journal onto its public representation. */
fun PostedJournal.toResponse(): JournalResponse =
    header
        .toResponse(
            lines = lines.map { it.toResponse(header.functionalCurrencyCode, accountNames) },
            reversedBy = reversedByJournalEntryId,
            actors = actors,
        ).copy(
            postingJournals = posting?.map { it.toPostedResponse() },
            reversedOnlyBy = reversedOnlyBy,
        )

private fun JournalLineView.toResponse(
    functionalCurrencyCode: String,
    accountNames: Map<UUID, GlAccountName>,
): JournalLineResponse =
    JournalLineResponse(
        lineNumber = lineNumber,
        accountId = accountId,
        accountCode = accountNames.getValue(accountId).code,
        accountName = accountNames.getValue(accountId).name,
        side = side,
        amount = amount.toPlainString(),
        currencyCode = currencyCode,
        functionalAmount = functionalAmount.toPlainString(),
        functionalCurrencyCode = functionalCurrencyCode,
        functionalPerUnitRate = exchangeRate.toPlainString(),
        narrative = narrative,
        subledgerReference = subledgerReference,
        sourceModule = sourceModule,
    )

private fun JournalEntryView.toResponse(
    lines: List<JournalLineResponse>,
    reversedBy: UUID?,
    actors: JournalActors?,
): JournalResponse =
    JournalResponse(
        id = id,
        entryNumber = entryNumber.toString(),
        entryType = entryType,
        branchId = branchId,
        fiscalPeriodId = fiscalPeriodId,
        postingDate = postingDate,
        businessDate = businessDate,
        currencyCode = currencyCode,
        functionalCurrencyCode = functionalCurrencyCode,
        totalFunctionalAmount = totalDebitFunctional.toPlainString(),
        lineCount = lineCount,
        narrative = narrative,
        reversesJournalEntryId = reversesJournalEntryId,
        reversedByJournalEntryId = reversedBy,
        postedAt = postedAt.atOffset(ZoneOffset.UTC),
        postedBy = actors?.postedBy.toResponse(),
        preparedBy = actors?.preparedBy.toResponse(),
        submittedBy = actors?.submittedBy.toResponse(),
        lines = lines,
    )

/** Projects a lineage onto its public, allow-listed representation. */
fun PostingLineage.toResponse(): JournalLineageResponse =
    JournalLineageResponse(
        postingRequest = request.toResponse(),
        journal =
            journal?.toResponse(
                lines = lines.map { it.toResponse(journal.functionalCurrencyCode, accountNames) },
                reversedBy = reversedByJournalEntryId,
                actors = actors,
            ),
        reversedByJournalEntryId = reversedByJournalEntryId,
        correctedByPostingRequestId = correctedByPostingRequestId,
    )

private fun PostingRequestView.toResponse(): PostingRequestResponse =
    PostingRequestResponse(
        id = id,
        sourceModule = sourceModule,
        sourceEntityType = sourceEntityType,
        sourceEntityId = sourceEntityId,
        sourceReference = sourceReference,
        eventCode = eventCode,
        status = status,
        postingRuleVersionId = postingRuleVersionId,
        correctsPostingRequestId = correctsPostingRequestId,
        postingDate = postingDate,
        businessDate = businessDate,
        postedAt = postedAt?.atOffset(ZoneOffset.UTC),
    )

private const val POSTED_BY =
    "Who posted the journal. Null for the system and for a person who is not a member of the " +
        "organisation."

private const val PREPARED_BY =
    "Who created the manual journal this one was posted from. Null for any other journal."

private const val MANUAL_SUBMITTED_BY =
    "Who submitted the manual journal this one was posted from. Null for any other journal."

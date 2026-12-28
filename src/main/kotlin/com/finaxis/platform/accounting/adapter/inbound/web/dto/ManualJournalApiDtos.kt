package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import com.finaxis.platform.accounting.application.GlAccountName
import com.finaxis.platform.accounting.application.RecordActors
import com.finaxis.platform.accounting.application.manual.ManualJournalDetail
import com.finaxis.platform.accounting.application.manual.ManualJournalPreview
import com.finaxis.platform.accounting.application.manual.ManualJournalPreviewLine
import com.finaxis.platform.accounting.application.manual.ManualJournalRevision
import com.finaxis.platform.accounting.domain.ManualJournal
import com.finaxis.platform.accounting.domain.ManualJournalLine
import com.finaxis.platform.accounting.domain.ManualJournalStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.ActorRef
import com.finaxis.platform.common.web.api.ActorRefResponse
import com.finaxis.platform.common.web.api.toResponse
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Pattern
import jakarta.validation.constraints.PositiveOrZero
import jakarta.validation.constraints.Size
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID

/** `chk_manual_journal_title`: a title is at most 200 characters. */
const val MANUAL_JOURNAL_TITLE_MAX_LENGTH = 200

/** `chk_manual_journal_narrative` and `chk_manual_journal_line_narrative`: at most 500. */
const val MANUAL_JOURNAL_NARRATIVE_MAX_LENGTH = 500

/** `ManualJournalPolicy.MAXIMUM_EXTERNAL_REFERENCE`: a document number, at most 100. */
const val MANUAL_JOURNAL_EXTERNAL_REFERENCE_MAX_LENGTH = 100

/** The most lines a draft may carry (`ManualJournalPolicy.MAXIMUM_LINES`). */
const val MANUAL_JOURNAL_MAX_LINES = 200

/** `NUMERIC(23, 6)`: at most 17 integer and 6 fractional digits; the sign is the service's. */
private const val AMOUNT_PATTERN = "^-?\\d{1,17}(\\.\\d{1,6})?$"

/**
 * `NUMERIC(20, 10)` and positive, as `LegConversionPolicy.requireRate` reads it: at most 10
 * significant integer and 10 fractional digits once leading and trailing zeros are set aside, at
 * least one of them non-zero. So `"129.500000000000"` and `"0001.5"` are accepted as the domain
 * accepts them, and whatever this accepts the domain accepts.
 */
private const val RATE_PATTERN = "^(?=.*[1-9])0*\\d{1,10}(\\.\\d{1,10}0*)?$"

/** `NUMERIC(23, 6)` and positive (`manual_journal_line`'s functional amount check). */
private const val POSITIVE_AMOUNT_PATTERN = "^(?=.*[1-9])\\d{1,17}(\\.\\d{1,6})?$"

/** `chk_manual_journal_line_currency`. */
private const val CURRENCY_PATTERN = "^[A-Z]{3}$"

/**
 * One line of a draft. Lines are numbered by their position in the list, from 1, so a body can
 * never carry a gap or a duplicate. [amount] is a plain decimal string, never a JSON number, so
 * no client's float parser can round it; whether it is positive and within the currency's minor
 * unit is the service's, with a named code.
 *
 * [functionalPerUnitRate] and [functionalAmount] are the maker's conversion (ADR 0050 decision 8),
 * plain decimal strings, both or neither: functional units per one unit of [currencyCode], and
 * the line's amount in the tenant's functional currency. A line in the functional currency may
 * omit both (it is stored at rate `1` and its amount); a foreign line may omit both while the
 * journal is a draft, and submission refuses one that does. One without the other is refused with
 * `accounting.exchange_rate_required`, and a pair that disagrees with [amount] with
 * `accounting.functional_amount_mismatch`; the rate is positive with at most 10 integer and 10
 * fractional digits, the functional amount positive with at most 17 integer and 6 fractional.
 */
data class ManualJournalLineRequest(
    @field:NotNull
    val side: PostingSide? = null,
    @field:NotNull
    val accountId: UUID? = null,
    @field:NotNull
    @field:Pattern(regexp = AMOUNT_PATTERN)
    @field:Schema(type = "string", example = "1000.00")
    val amount: String? = null,
    @field:NotNull
    @field:Pattern(regexp = CURRENCY_PATTERN)
    @field:Schema(example = "KES")
    val currencyCode: String? = null,
    @field:Size(max = MANUAL_JOURNAL_NARRATIVE_MAX_LENGTH)
    val narrative: String? = null,
    @field:Pattern(regexp = RATE_PATTERN)
    @field:Schema(type = "string", nullable = true, example = "129.5")
    val functionalPerUnitRate: String? = null,
    @field:Pattern(regexp = POSITIVE_AMOUNT_PATTERN)
    @field:Schema(type = "string", nullable = true, example = "12950.00")
    val functionalAmount: String? = null,
    @field:Schema(
        defaultValue = "false",
        description =
            "The line settles a foreign monetary balance (ADR 0058): the draft balances at the " +
                "declared market rate and the engine restates the line at the position's " +
                "carrying value at approval, booking the realised gain or loss to the " +
                "FX_REALISED account. Needs that account, and a foreign monetary line account.",
    )
    val settlesAtCarrying: Boolean = false,
)

/**
 * Request payload for a draft manual journal. The draft is always created in `DRAFT` and its maker
 * is the caller; neither comes from this body. A blank [title] or [narrative] is refused by the
 * service (and recorded `DENIED`), not here.
 */
data class CreateManualJournalRequest(
    @field:NotNull
    @field:Size(max = MANUAL_JOURNAL_TITLE_MAX_LENGTH)
    val title: String? = null,
    @field:NotNull
    @field:Size(max = MANUAL_JOURNAL_NARRATIVE_MAX_LENGTH)
    val narrative: String? = null,
    @field:Size(max = MANUAL_JOURNAL_EXTERNAL_REFERENCE_MAX_LENGTH)
    val externalReference: String? = null,
    @field:Schema(description = "Absent: the caller's selected branch, when there is one.")
    val branchId: UUID? = null,
    @field:Schema(example = "15-01-2027", description = "dd-MM-yyyy")
    val transactionDate: LocalDate? = null,
    @field:Schema(example = "15-01-2027", description = "dd-MM-yyyy")
    val valueDate: LocalDate? = null,
    @field:Schema(example = "15-01-2027", description = "dd-MM-yyyy")
    val postingDate: LocalDate? = null,
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    @field:NotNull
    @field:Size(min = 1, max = MANUAL_JOURNAL_MAX_LINES)
    val lines: List<@Valid ManualJournalLineRequest>? = null,
)

/**
 * Request payload for amending a `DRAFT`. Every field but [rowVersion] is optional and an absent
 * field is left unchanged; supplying [lines] replaces the whole line set. `external_reference`,
 * `branch_id` and the three dates tell absent from an explicit JSON `null`, which clears them
 * ([Optional] is the carrier: a Kotlin `null` is absent and an empty [Optional] is the explicit
 * `null`). An explicit `null` for any other field is a 400, never a silent "keep".
 */
data class AmendManualJournalRequest(
    @field:NotNull
    @field:PositiveOrZero
    @field:Schema(description = "The draft's row_version as the maker read it.")
    val rowVersion: Long? = null,
    @param:JsonSetter(nulls = Nulls.FAIL)
    @field:Size(max = MANUAL_JOURNAL_TITLE_MAX_LENGTH)
    val title: String? = null,
    @param:JsonSetter(nulls = Nulls.FAIL)
    @field:Size(max = MANUAL_JOURNAL_NARRATIVE_MAX_LENGTH)
    val narrative: String? = null,
    @field:Schema(type = "string", nullable = true, description = "An explicit null clears it.")
    val externalReference: Optional<
        @Size(max = MANUAL_JOURNAL_EXTERNAL_REFERENCE_MAX_LENGTH)
        String,
    >? =
        null,
    @field:Schema(
        type = "string",
        format = "uuid",
        nullable = true,
        description = "An explicit null makes the draft tenant-level.",
    )
    val branchId: Optional<UUID>? = null,
    @field:Schema(
        type = "string",
        nullable = true,
        example = "15-01-2027",
        description = "dd-MM-yyyy; an explicit null clears it.",
    )
    val transactionDate: Optional<LocalDate>? = null,
    @field:Schema(
        type = "string",
        nullable = true,
        example = "15-01-2027",
        description = "dd-MM-yyyy; an explicit null clears it.",
    )
    val valueDate: Optional<LocalDate>? = null,
    @field:Schema(
        type = "string",
        nullable = true,
        example = "15-01-2027",
        description = "dd-MM-yyyy; an explicit null clears it.",
    )
    val postingDate: Optional<LocalDate>? = null,
    @param:JsonSetter(nulls = Nulls.FAIL, contentNulls = Nulls.FAIL)
    @field:Size(min = 1, max = MANUAL_JOURNAL_MAX_LINES)
    val lines: List<@Valid ManualJournalLineRequest>? = null,
) {
    /** True when the body names nothing to amend besides [rowVersion]. */
    fun isEmpty(): Boolean =
        listOf(
            title,
            narrative,
            externalReference,
            branchId,
            transactionDate,
            valueDate,
            postingDate,
            lines,
        ).all { it == null }
}

/**
 * Request payload of a manual-journal act. The reason is optional on the wire because the service
 * owns which acts require one, records a missing one as a `DENIED` audit row (#389) and bounds its
 * length, so the body carries no constraint that would answer first or differently: the reason
 * is deliberately unbounded here, and the service caps it with an audited refusal.
 */
data class ManualJournalTransitionRequest(
    val reason: String? = null,
)

/** One line of a manual journal as stored: the amount is its plain decimal, unrounded. */
data class ManualJournalLineResponse(
    val lineNumber: Int,
    val accountId: UUID,
    @field:Schema(description = "The account's code.", example = "1000")
    val accountCode: String,
    @field:Schema(description = "The account's present name.", example = "Cash at bank")
    val accountName: String,
    val side: PostingSide,
    @field:Schema(type = "string", example = "1000.00")
    val amount: String,
    val currencyCode: String,
    val narrative: String?,
    @field:Schema(
        type = "string",
        nullable = true,
        example = "129.5",
        description =
            "Functional units per one unit of currency_code. 1 on a functional-currency line; " +
                "null on a draft foreign line that has no conversion yet.",
    )
    val functionalPerUnitRate: String?,
    @field:Schema(
        type = "string",
        nullable = true,
        example = "12950.00",
        description =
            "The line's amount in the functional currency; equal to amount on a " +
                "functional-currency line, null on a draft foreign line with no conversion yet.",
    )
    val functionalAmount: String?,
    @field:Schema(description = "The line is restated at the carrying value at approval.")
    val settlesAtCarrying: Boolean,
)

/** A manual journal without its lines, as the listing carries it. */
data class ManualJournalSummaryResponse(
    val id: UUID,
    val status: ManualJournalStatus,
    val title: String,
    val narrative: String,
    val externalReference: String?,
    val branchId: UUID?,
    @field:Schema(nullable = true)
    val transactionDate: LocalDate?,
    @field:Schema(nullable = true)
    val valueDate: LocalDate?,
    @field:Schema(nullable = true)
    val postingDate: LocalDate?,
    val statusReason: String?,
    @field:Schema(description = "The posted journal; set once the manual journal is POSTED.")
    val journalEntryId: UUID?,
    val rowVersion: Long,
    @field:Schema(description = CREATED_BY)
    val createdBy: ActorRefResponse?,
    @field:Schema(description = SUBMITTED_BY)
    val submittedBy: ActorRefResponse?,
    @field:Schema(description = APPROVED_BY)
    val approvedBy: ActorRefResponse?,
)

/** A manual journal with its lines inline. */
data class ManualJournalResponse(
    val id: UUID,
    val status: ManualJournalStatus,
    val title: String,
    val narrative: String,
    val externalReference: String?,
    val branchId: UUID?,
    @field:Schema(nullable = true)
    val transactionDate: LocalDate?,
    @field:Schema(nullable = true)
    val valueDate: LocalDate?,
    @field:Schema(nullable = true)
    val postingDate: LocalDate?,
    val statusReason: String?,
    @field:Schema(description = "The posted journal; set once the manual journal is POSTED.")
    val journalEntryId: UUID?,
    val rowVersion: Long,
    @field:Schema(description = CREATED_BY)
    val createdBy: ActorRefResponse?,
    @field:Schema(description = SUBMITTED_BY)
    val submittedBy: ActorRefResponse?,
    @field:Schema(description = APPROVED_BY)
    val approvedBy: ActorRefResponse?,
    @field:Schema(description = "The tenant's functional currency.", example = "KES")
    val functionalCurrencyCode: String,
    val lines: List<ManualJournalLineResponse>,
)

/** An approved manual journal and the journal it posted. */
data class ManualJournalApprovalResponse(
    val manualJournal: ManualJournalResponse,
    val journalEntryId: UUID,
    @field:Schema(description = "The posted journal's gapless entry number.")
    val entryNumber: String,
    @field:Schema(example = "15-01-2027", description = "The business date it was posted on.")
    val businessDate: LocalDate,
    val lineCount: Int,
)

/**
 * What a manual journal would post now. With no `problems` the lines are the posted ones; with one
 * about the lines they are the journal's own, and the totals are null.
 */
data class ManualJournalPreviewResponse(
    @field:Schema(description = "The tenant's functional currency.", example = "KES")
    val functionalCurrencyCode: String,
    val lines: List<ManualJournalPreviewLineResponse>,
    @field:Schema(type = "string", nullable = true, example = "52800.00")
    val totalDebitFunctional: String?,
    @field:Schema(type = "string", nullable = true, example = "52800.00")
    val totalCreditFunctional: String?,
    val problems: List<ExpectedRefusalResponse>,
)

/** One line as it would post. */
data class ManualJournalPreviewLineResponse(
    val lineNumber: Int,
    val accountId: UUID,
    @field:Schema(description = "The account's code.", example = "1000")
    val accountCode: String,
    @field:Schema(description = "The account's present name.", example = "Cash at bank")
    val accountName: String,
    val side: PostingSide,
    @field:Schema(type = "string", example = "400.00")
    val amount: String,
    val currencyCode: String,
    val narrative: String?,
    @field:Schema(type = "string", nullable = true, example = "132")
    val functionalPerUnitRate: String?,
    @field:Schema(
        type = "string",
        nullable = true,
        example = "51800.00",
        description = "On a settlement line, the carrying value of what it settles.",
    )
    val functionalAmount: String?,
    @field:Schema(
        type = "string",
        nullable = true,
        example = "52800.00",
        description = "On a settlement line, its value at the declared rate; null on any other.",
    )
    val marketFunctionalAmount: String?,
    val settlesAtCarrying: Boolean,
    @field:Schema(description = "The realised gain or loss that posting adds; nobody entered it.")
    val addedOnPosting: Boolean,
)

/** One version of a draft that an amendment replaced, oldest first. */
data class ManualJournalRevisionResponse(
    val revisionNumber: Int,
    val replacedRowVersion: Long,
    val title: String,
    val narrative: String,
    val externalReference: String?,
    val branchId: UUID?,
    @field:Schema(nullable = true)
    val transactionDate: LocalDate?,
    @field:Schema(nullable = true)
    val valueDate: LocalDate?,
    @field:Schema(nullable = true)
    val postingDate: LocalDate?,
    val lines: List<ManualJournalLineResponse>,
    val amendedBy: UUID,
    @field:Schema(description = "ISO-8601 offset date-time.")
    val amendedAt: OffsetDateTime,
    @field:Schema(description = PEOPLE_NOTE)
    val people: List<ActorRefResponse>? = null,
)

/** Projects a line onto its public representation; the amount is the stored plain decimal. */
fun ManualJournalLine.toResponse(
    accountNames: Map<UUID, GlAccountName>,
): ManualJournalLineResponse =
    ManualJournalLineResponse(
        lineNumber = lineNumber,
        accountId = accountId,
        accountCode = accountNames.getValue(accountId).code,
        accountName = accountNames.getValue(accountId).name,
        side = side,
        amount = amount.toPlainString(),
        currencyCode = currencyCode,
        narrative = narrative,
        functionalPerUnitRate = functionalPerUnitRate?.toPlainString(),
        functionalAmount = functionalAmount?.toPlainString(),
        settlesAtCarrying = settlesAtCarrying,
    )

/** Projects a manual journal, without its lines, onto its public representation. */
fun ManualJournal.toSummaryResponse(actors: RecordActors?): ManualJournalSummaryResponse =
    ManualJournalSummaryResponse(
        id = id,
        status = status,
        title = title,
        narrative = narrative,
        externalReference = externalReference,
        branchId = branchId,
        transactionDate = transactionDate,
        valueDate = valueDate,
        postingDate = postingDate,
        statusReason = statusReason,
        journalEntryId = journalEntryId,
        rowVersion = rowVersion,
        createdBy = actors?.createdBy.toResponse(),
        submittedBy = actors?.submittedBy.toResponse(),
        approvedBy = actors?.approvedBy.toResponse(),
    )

/** Projects a manual journal with its lines onto its public representation. */
fun ManualJournalDetail.toResponse(actors: RecordActors?): ManualJournalResponse =
    ManualJournalResponse(
        id = journal.id,
        status = journal.status,
        title = journal.title,
        narrative = journal.narrative,
        externalReference = journal.externalReference,
        branchId = journal.branchId,
        transactionDate = journal.transactionDate,
        valueDate = journal.valueDate,
        postingDate = journal.postingDate,
        statusReason = journal.statusReason,
        journalEntryId = journal.journalEntryId,
        rowVersion = journal.rowVersion,
        createdBy = actors?.createdBy.toResponse(),
        submittedBy = actors?.submittedBy.toResponse(),
        approvedBy = actors?.approvedBy.toResponse(),
        functionalCurrencyCode = functionalCurrencyCode,
        lines = lines.map { it.toResponse(accountNames) },
    )

/** Projects a preview onto its public representation. */
fun ManualJournalPreview.toResponse(): ManualJournalPreviewResponse =
    ManualJournalPreviewResponse(
        functionalCurrencyCode = functionalCurrencyCode,
        lines = lines.map { it.toResponse(accountNames.getValue(it.leg.accountId)) },
        totalDebitFunctional = totalDebit?.toPlainString(),
        totalCreditFunctional = totalCredit?.toPlainString(),
        problems = problems.map { it.toResponse() },
    )

private fun ManualJournalPreviewLine.toResponse(account: GlAccountName) =
    ManualJournalPreviewLineResponse(
        lineNumber = lineNumber,
        accountId = leg.accountId,
        accountCode = account.code,
        accountName = account.name,
        side = leg.side,
        amount = leg.amount.amount.toPlainString(),
        currencyCode = leg.amount.currency,
        narrative = leg.narrative,
        functionalPerUnitRate = leg.functionalPerUnitRate?.toPlainString(),
        functionalAmount = leg.functionalAmount?.toPlainString(),
        marketFunctionalAmount = leg.marketFunctionalAmount?.toPlainString(),
        settlesAtCarrying = leg.settlesAtCarrying,
        addedOnPosting = addedOnPosting,
    )

/** Projects a replaced draft version onto its public representation. */
fun ManualJournalRevision.toResponse(
    people: Map<UUID, ActorRef>? = null,
): ManualJournalRevisionResponse =
    ManualJournalRevisionResponse(
        revisionNumber = revisionNumber,
        replacedRowVersion = replacedRowVersion,
        title = title,
        narrative = narrative,
        externalReference = externalReference,
        branchId = branchId,
        transactionDate = transactionDate,
        valueDate = valueDate,
        postingDate = postingDate,
        lines = lines.map { it.toResponse(accountNames) },
        amendedBy = amendedBy,
        amendedAt = amendedAt.atOffset(ZoneOffset.UTC),
        people = people?.namesOf(personIds()),
    )

/** Whom this record names by id. */
internal fun ManualJournalRevision.personIds() = listOf(amendedBy)

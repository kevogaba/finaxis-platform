package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.application.revaluation.FxRevaluationLineRecord
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationPreview
import com.finaxis.platform.accounting.application.revaluation.FxRevaluationRunRecord
import com.finaxis.platform.accounting.application.revaluation.RevaluationLine
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** Request payload that runs the revaluation of one fiscal period. */
data class RunFxRevaluationRequest(
    @field:NotNull
    @field:Schema(description = "The fiscal period to revalue, as of its last day.")
    val fiscalPeriodId: UUID? = null,
)

/** One monetary foreign position as the revaluation sees it, amounts as plain decimal strings. */
data class FxRevaluationLineResponse(
    val accountId: UUID,
    val accountCode: String?,
    val branchId: UUID?,
    val currencyCode: String,
    val foreignBalance: String,
    val functionalBalance: String,
    val closingRate: String?,
    val targetFunctional: String?,
    val adjustmentFunctional: String?,
    val journalEntryId: UUID?,
)

/** The computed revaluation of a fiscal period, written nowhere. */
data class FxRevaluationPreviewResponse(
    val fiscalPeriodId: UUID,
    @field:Schema(type = "string", example = "31-08-2026")
    val revaluationDate: LocalDate,
    val functionalCurrencyCode: String,
    val applicable: Boolean,
    val missingRateCurrencies: List<String>,
    val linesConsidered: Int,
    val linesAdjusted: Int,
    val lines: List<FxRevaluationLineResponse>,
)

/** A run's evidence row. */
data class FxRevaluationRunResponse(
    val id: UUID,
    val fiscalPeriodId: UUID,
    val runNumber: Int,
    @field:Schema(type = "string", example = "31-08-2026")
    val revaluationDate: LocalDate,
    val functionalCurrencyCode: String,
    val linesConsidered: Int,
    val linesAdjusted: Int,
    val journalsPosted: Int,
    val createdAt: OffsetDateTime,
    val createdBy: UUID,
)

/** A run with its lines (a page of them on the detail route). */
data class FxRevaluationRunDetailResponse(
    val run: FxRevaluationRunResponse,
    val lines: List<FxRevaluationLineResponse>,
    val page: Int,
    val pageSize: Int,
    val totalLines: Long,
)

/** Projects a run onto its public representation. */
fun FxRevaluationRunRecord.toResponse() =
    FxRevaluationRunResponse(
        id = id,
        fiscalPeriodId = fiscalPeriodId,
        runNumber = runNumber,
        revaluationDate = revaluationDate,
        functionalCurrencyCode = functionalCurrencyCode,
        linesConsidered = linesConsidered,
        linesAdjusted = linesAdjusted,
        journalsPosted = journalsPosted,
        createdAt = createdAt,
        createdBy = createdBy,
    )

/** Projects a stored line onto its public representation. */
fun FxRevaluationLineRecord.toResponse() =
    FxRevaluationLineResponse(
        accountId = accountId,
        accountCode = null,
        branchId = branchId,
        currencyCode = currencyCode,
        foreignBalance = foreignBalance.toPlainString(),
        functionalBalance = functionalBalance.toPlainString(),
        closingRate = closingRate.toPlainString(),
        targetFunctional = targetFunctional.toPlainString(),
        adjustmentFunctional = adjustmentFunctional.toPlainString(),
        journalEntryId = journalEntryId,
    )

/** Projects a computed line onto its public representation. */
fun RevaluationLine.toResponse() =
    FxRevaluationLineResponse(
        accountId = position.accountId,
        accountCode = position.accountCode,
        branchId = position.branchId,
        currencyCode = position.currencyCode,
        foreignBalance = position.foreignBalance.toPlainString(),
        functionalBalance = position.functionalBalance.toPlainString(),
        closingRate = rate?.functionalPerUnitRate?.toPlainString(),
        targetFunctional = target?.toPlainString(),
        adjustmentFunctional = adjustment?.toPlainString(),
        journalEntryId = null,
    )

/** Projects a preview onto its public representation. */
fun FxRevaluationPreview.toResponse() =
    FxRevaluationPreviewResponse(
        fiscalPeriodId = fiscalPeriodId,
        revaluationDate = asOf,
        functionalCurrencyCode = functionalCurrencyCode,
        applicable = !plan.notApplicable,
        missingRateCurrencies = plan.missingRateCurrencies,
        linesConsidered = plan.lines.size,
        linesAdjusted = plan.adjustments.size,
        lines = plan.lines.map { it.toResponse() },
    )

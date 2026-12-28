package com.finaxis.platform.deposits.adapter.inbound.web.dto

import com.finaxis.platform.deposits.application.opening.DepositImportReport
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size

/** A file of what one family's accounts held. */
data class ImportDepositOpeningsRequest(
    @field:NotNull
    @field:Size(min = 1, max = MAX_CSV_CHARACTERS)
    @field:Schema(
        description = "The file's text. Its first line is exactly the header the route names.",
    )
    val csv: String?,
    @field:NotNull
    @field:Schema(description = "Whether to check the file and load nothing.")
    val checkOnly: Boolean?,
) {
    override fun toString(): String = "ImportDepositOpeningsRequest(checkOnly=$checkOnly)"

    private companion object {
        const val MAX_CSV_CHARACTERS = 300_000
    }
}

/** What a file holds, and whether it was loaded. */
data class DepositImportReportResponse(
    @field:Schema(description = "Whether the file was loaded: not when only checked or at fault.")
    val loaded: Boolean,
    val rowCount: Int,
    @field:Schema(description = "All of them; `problems` lists the first 500 by row.")
    val problemCount: Int,
    val problems: List<DepositImportProblemResponse>,
    @field:Schema(
        description =
            "What the rows of this file total, for each branch; empty when it is at fault.",
    )
    val fileTotals: List<DepositOpeningTotalResponse>,
    @field:Schema(
        description =
            "What the family's whole detail of the batch now totals; empty unless the file was " +
                "loaded.",
    )
    val totals: List<DepositOpeningTotalResponse>,
)

/** A row at fault; the header is row 1. It never carries the cell. */
data class DepositImportProblemResponse(
    val row: Int,
    @field:Schema(example = "member_unknown")
    val code: String,
)

private const val MAX_LISTED_ROWS = 500

/** The response of a report. */
internal fun DepositImportReport.toResponse() =
    DepositImportReportResponse(
        loaded = loaded,
        rowCount = rowCount,
        problemCount = problems.size,
        problems =
            problems.take(MAX_LISTED_ROWS).map { DepositImportProblemResponse(it.row, it.code) },
        fileTotals = fileTotals.map { it.toResponse() },
        totals = totals.map { it.toResponse() },
    )

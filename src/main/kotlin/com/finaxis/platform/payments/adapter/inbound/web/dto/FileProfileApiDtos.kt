package com.finaxis.platform.payments.adapter.inbound.web.dto

import com.finaxis.platform.payments.application.profile.FileProfile
import com.finaxis.platform.payments.application.profile.NewFileProfile
import com.finaxis.platform.payments.domain.AmountDirection
import com.finaxis.platform.payments.domain.ColumnMeaning
import com.finaxis.platform.payments.domain.FileColumn
import com.finaxis.platform.payments.domain.FileDelimiter
import com.finaxis.platform.payments.domain.FileEncoding
import com.finaxis.platform.payments.domain.FileFormat
import com.finaxis.platform.payments.domain.FileKind
import com.finaxis.platform.payments.domain.FileLayout
import com.finaxis.platform.payments.domain.FileProfileStatus
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.Valid
import jakarta.validation.constraints.NotNull
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** A file profile to create. */
data class CreateFileProfileRequest(
    @field:NotNull
    @field:Schema(example = "BANK_STATEMENT_V1", description = "Unique in the tenant.")
    val code: String?,
    @field:NotNull
    @field:Schema(example = "Statement downloaded from the bank's portal")
    val name: String?,
    @field:NotNull
    val kind: FileKind?,
    @field:NotNull
    val format: FileFormat?,
    @field:Valid
    @field:Schema(description = "Needed for CSV, and refused for a published format.")
    val layout: FileLayoutRequest?,
)

/** How a CSV file is laid out; what is omitted takes the default shown. */
data class FileLayoutRequest(
    @field:NotNull
    @field:Schema(description = "In the order written, for a file the system produces.")
    val columns: List<@Valid FileColumnRequest>?,
    @field:Schema(defaultValue = "COMMA")
    val delimiter: FileDelimiter?,
    @field:Schema(defaultValue = "UTF_8")
    val encoding: FileEncoding?,
    @field:Schema(defaultValue = "true")
    val hasHeader: Boolean?,
    @field:Schema(defaultValue = "0", description = "Lines before the header; at most 100.")
    val skipLines: Int?,
    @field:Schema(defaultValue = "0", description = "Lines after the last entry; at most 100.")
    val footerLines: Int?,
    @field:Schema(example = "dd/MM/yyyy", description = "A statement's; only the day is kept.")
    val dateFormat: String?,
    @field:Schema(defaultValue = ".")
    val decimalSeparator: String?,
    @field:Schema(example = ",")
    val groupSeparator: String?,
    @field:Schema(description = "How a statement tells money in from money out.")
    val direction: AmountDirection?,
    @field:Schema(description = "The codes of money in, for the direction CODE.")
    val inCodes: List<String>?,
    @field:Schema(description = "The codes of money out, for the direction CODE.")
    val outCodes: List<String>?,
    @field:Schema(description = "With a STATUS column: lines with another status are skipped.")
    val acceptedStatuses: List<String>?,
)

/** One column. */
data class FileColumnRequest(
    @field:NotNull
    val meaning: ColumnMeaning?,
    @field:Schema(description = "The header's exact text, when the file has a header line.")
    val header: String?,
    @field:Schema(description = "From 1, for a file that is read and has no header line.")
    val position: Int?,
    @field:Schema(description = "The text of a FIXED_TEXT column.")
    val text: String?,
)

/** A file profile; [layout] is null for a published format. */
data class FileProfileResponse(
    val id: UUID,
    val code: String,
    val name: String,
    val kind: FileKind,
    val format: FileFormat,
    val layout: FileLayoutResponse?,
    val status: FileProfileStatus,
    val createdAt: OffsetDateTime,
    val rowVersion: Long,
)

/** How a CSV file is laid out. */
data class FileLayoutResponse(
    val columns: List<FileColumnResponse>,
    val delimiter: FileDelimiter,
    val encoding: FileEncoding,
    val hasHeader: Boolean,
    val skipLines: Int,
    val footerLines: Int,
    val dateFormat: String?,
    val decimalSeparator: String,
    val groupSeparator: String?,
    val direction: AmountDirection?,
    val inCodes: List<String>,
    val outCodes: List<String>,
    val acceptedStatuses: List<String>,
)

/** One column. */
data class FileColumnResponse(
    val meaning: ColumnMeaning,
    val header: String?,
    val position: Int?,
    val text: String?,
)

/** The profile the request states. */
internal fun CreateFileProfileRequest.toNewProfile() =
    NewFileProfile(
        code = checkNotNull(code),
        name = checkNotNull(name),
        kind = checkNotNull(kind),
        format = checkNotNull(format),
        layout = layout?.toLayout(),
    )

private fun FileLayoutRequest.toLayout(): FileLayout {
    val defaults = FileLayout(columns = emptyList())
    return FileLayout(
        columns =
            checkNotNull(columns).map {
                FileColumn(checkNotNull(it.meaning), it.header, it.position, it.text)
            },
        delimiter = delimiter ?: defaults.delimiter,
        encoding = encoding ?: defaults.encoding,
        hasHeader = hasHeader ?: defaults.hasHeader,
        skipLines = skipLines ?: defaults.skipLines,
        footerLines = footerLines ?: defaults.footerLines,
        dateFormat = dateFormat,
        decimalSeparator = decimalSeparator ?: defaults.decimalSeparator,
        groupSeparator = groupSeparator,
        direction = direction,
        inCodes = inCodes.orEmpty(),
        outCodes = outCodes.orEmpty(),
        acceptedStatuses = acceptedStatuses.orEmpty(),
    )
}

/** The response of one file profile. */
internal fun FileProfile.toResponse() =
    FileProfileResponse(
        id = id,
        code = code,
        name = name,
        kind = kind,
        format = format,
        layout = layout?.toResponse(),
        status = status,
        createdAt = createdAt.atOffset(ZoneOffset.UTC),
        rowVersion = rowVersion,
    )

private fun FileLayout.toResponse() =
    FileLayoutResponse(
        columns =
            columns.map { FileColumnResponse(it.meaning, it.header, it.position, it.text) },
        delimiter = delimiter,
        encoding = encoding,
        hasHeader = hasHeader,
        skipLines = skipLines,
        footerLines = footerLines,
        dateFormat = dateFormat,
        decimalSeparator = decimalSeparator,
        groupSeparator = groupSeparator,
        direction = direction,
        inCodes = inCodes,
        outCodes = outCodes,
        acceptedStatuses = acceptedStatuses,
    )

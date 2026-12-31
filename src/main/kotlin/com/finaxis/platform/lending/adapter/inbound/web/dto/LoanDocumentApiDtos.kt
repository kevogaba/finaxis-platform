package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.finaxis.platform.lending.application.applications.LoanDocumentChange
import com.finaxis.platform.lending.application.query.LoanDocumentSet
import com.finaxis.platform.lending.application.query.VisibleLoanDocument
import com.finaxis.platform.lending.domain.LoanDocumentType
import io.swagger.v3.oas.annotations.media.Schema
import java.time.OffsetDateTime
import java.util.UUID

/** The files of an application. */
data class LoanDocumentsResponse(
    @field:Schema(description = "The application's, which a change to its files names.")
    val rowVersion: Long,
    @field:Schema(description = "Whether you may open them.")
    val mayOpen: Boolean,
    val documents: List<LoanDocumentResponse>,
)

/** One file. */
data class LoanDocumentResponse(
    val id: UUID,
    val documentType: LoanDocumentType,
    val contentType: String?,
    val sizeBytes: Long?,
    val addedBy: UUID?,
    val addedAt: OffsetDateTime,
)

/** What a change to a file answers. */
data class LoanDocumentChangeResponse(
    val id: UUID,
    val loanApplicationId: UUID,
    @field:Schema(description = "The application's.")
    val rowVersion: Long,
)

internal fun LoanDocumentSet.toResponse() =
    LoanDocumentsResponse(rowVersion, mayOpen, documents.map { it.toResponse() })

private fun VisibleLoanDocument.toResponse() =
    LoanDocumentResponse(
        id = document.id,
        documentType = document.type,
        contentType = file?.contentType,
        sizeBytes = file?.sizeBytes,
        addedBy = document.addedBy,
        addedAt = document.addedAt.atUtc(),
    )

internal fun LoanDocumentChange.toResponse() =
    LoanDocumentChangeResponse(documentId, application.id, application.rowVersion)

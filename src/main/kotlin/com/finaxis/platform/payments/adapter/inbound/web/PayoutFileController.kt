package com.finaxis.platform.payments.adapter.inbound.web

import com.finaxis.platform.common.web.idempotency.IdempotencyScopeKind
import com.finaxis.platform.common.web.idempotency.IdempotentMutation
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.payments.adapter.inbound.web.dto.PayoutBatchResponse
import com.finaxis.platform.payments.adapter.inbound.web.dto.toResponse
import com.finaxis.platform.payments.application.payout.PayoutFileService
import com.finaxis.platform.payments.domain.PaymentPermissions
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.responses.ApiResponses
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * The file of an approved batch, made once, and what the bank did with it (#572, ADR 0067 M4).
 */
@RestController
@RequestMapping(ApiPaths.Routes.PAYOUT_BATCHES, version = ApiPaths.VERSION)
@Tag(name = "Payout batches", description = "Files that pay members (#572)")
@SecurityRequirement(name = "bearer-key")
class PayoutFileController(
    private val files: PayoutFileService,
) {
    /** Makes the file. */
    @PostMapping("/{payout_batch_id}/export")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Export a payout batch",
        description =
            "Makes the file of an APPROVED batch whose payouts are all posted, in the layout " +
                "of its settlement account, and keeps it encrypted. It is made once. " +
                "Requires `payout.prepare` tenant-wide.",
        parameters = [
            Parameter(
                name = "Idempotency-Key",
                description = "Optional UUID; the server generates one when omitted.",
                `in` = ParameterIn.HEADER,
                schema = Schema(type = "string", format = "uuid"),
            ),
        ],
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "The exported batch",
            content = [Content(schema = Schema(implementation = PayoutBatchResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No payout batch has this id in the tenant",
        ),
        ApiResponse(
            responseCode = "409",
            description =
                "The batch is not APPROVED, was exported already, or a payout still waits to " +
                    "be posted",
        ),
        ApiResponse(
            responseCode = "503",
            description = "The document store cannot be used (`document_store.unavailable`)",
        ),
    )
    fun export(
        @PathVariable("payout_batch_id") batchId: UUID,
    ): PayoutBatchResponse = files.export(PaymentCaller.tenant(), batchId).toResponse()

    /** Downloads the file. */
    @GetMapping("/{payout_batch_id}/file")
    @Operation(
        summary = "Download the file of a payout batch",
        description =
            "Returns the file that was made, the same every time; each download is audited. " +
                "It names members and their accounts. Requires `payout.prepare` tenant-wide.",
    )
    @ApiResponses(
        ApiResponse(responseCode = "200", description = "The file"),
        ApiResponse(
            responseCode = "404",
            description = "No payout batch has this id in the tenant, or its file was not made",
        ),
        ApiResponse(
            responseCode = "503",
            description = "The document store cannot be used (`document_store.unavailable`)",
        ),
    )
    fun download(
        @PathVariable("payout_batch_id") batchId: UUID,
    ): ResponseEntity<ByteArray> =
        ResponseEntity
            .ok()
            .contentType(MediaType.APPLICATION_OCTET_STREAM)
            .cacheControl(CacheControl.noStore())
            .header("X-Content-Type-Options", "nosniff")
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment")
            .body(files.download(PaymentCaller.tenant(), batchId))

    /** Settles a batch. */
    @PostMapping("/{payout_batch_id}/settle")
    @PreAuthorize("hasAuthority('${PaymentPermissions.PAYOUT_PREPARE}')")
    @IdempotentMutation(scope = IdempotencyScopeKind.TENANT)
    @Operation(
        summary = "Settle a payout batch",
        description =
            "Confirms every payout of an EXPORTED batch that is still ISSUED, once the ones " +
                "that failed are recorded. Requires `payout.prepare` tenant-wide.",
        parameters = [
            Parameter(
                name = "Idempotency-Key",
                description = "Optional UUID; the server generates one when omitted.",
                `in` = ParameterIn.HEADER,
                schema = Schema(type = "string", format = "uuid"),
            ),
        ],
    )
    @ApiResponses(
        ApiResponse(
            responseCode = "200",
            description = "The settled batch",
            content = [Content(schema = Schema(implementation = PayoutBatchResponse::class))],
        ),
        ApiResponse(
            responseCode = "404",
            description = "No payout batch has this id in the tenant",
        ),
        ApiResponse(responseCode = "409", description = "The batch is not EXPORTED"),
    )
    fun settle(
        @PathVariable("payout_batch_id") batchId: UUID,
    ): PayoutBatchResponse = files.settle(PaymentCaller.tenant(), batchId).toResponse()
}

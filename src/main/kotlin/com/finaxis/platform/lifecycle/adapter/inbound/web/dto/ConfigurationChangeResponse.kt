package com.finaxis.platform.lifecycle.adapter.inbound.web.dto

import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.util.UUID

/**
 * One configuration change as the API serves it (#504, ADR 0060 D9). Each side is JSON text;
 * a sensitive value is served as the mask with [valueMasked] set.
 */
data class ConfigurationChangeResponse(
    val id: UUID,
    val occurredAt: Instant,
    val actorType: String,
    val actorUserId: UUID?,
    val approvedBy: UUID?,
    val branchId: UUID?,
    val module: String,
    val entityType: String,
    val entityId: UUID,
    val tableAffected: String,
    val columnAffected: String,
    val changeKind: String,
    @field:Schema(
        description =
            "JSON text of the value before the change; null when the change kind has no " +
                "before-side (ADD). A column that held SQL NULL is the JSON text null. The " +
                "mask when value_masked.",
    )
    val oldValueJson: String?,
    @field:Schema(
        description =
            "JSON text of the value after the change; null when the change kind has no " +
                "after-side (DELETE). A column that holds SQL NULL after the change is the JSON " +
                "text null. The mask when value_masked.",
    )
    val newValueJson: String?,
    val valueMasked: Boolean,
    val requestId: String?,
)

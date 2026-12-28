package com.finaxis.platform.lifecycle.adapter.inbound.web.dto

import com.finaxis.platform.common.web.api.ActorRefResponse
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import java.time.OffsetDateTime
import java.util.UUID

/** Asks for a maker-checker switch to be turned off. */
data class ProposeSwitchOffRequest(
    /** The switch's setting key. Not `setting_key`: an idempotent replay refuses `key` names. */
    @field:NotBlank
    @field:Size(max = 100)
    val setting: String?,
    @field:NotBlank
    @field:Size(max = 500)
    val reason: String?,
)

/** Rejects a request to turn a switch off. */
data class RejectSwitchOffRequest(
    @field:NotBlank
    @field:Size(max = 500)
    val reason: String?,
)

/** A request to turn a maker-checker switch off. */
data class SwitchOffRequestResponse(
    val id: UUID,
    val setting: String,
    val status: String,
    val requestReason: String,
    val requestedBy: UUID,
    val requestedAt: OffsetDateTime,
    val decidedBy: UUID?,
    val decidedAt: OffsetDateTime?,
    val decisionReason: String?,
    @field:Schema(
        description =
            "Who asked and who decided, with their names. Someone who is not a member of the " +
                "tenant is left out. Null on the answer of a write.",
    )
    val people: List<ActorRefResponse>? = null,
)

/** Which decisions of the tenant need a second person. */
data class SwitchStatesResponse(
    val switches: List<SwitchStateResponse>,
)

/** One maker-checker switch. */
data class SwitchStateResponse(
    @field:Schema(example = "require_maker_checker_for_employers")
    val setting: String,
    val secondPersonRequired: Boolean,
)

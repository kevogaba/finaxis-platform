package com.finaxis.platform.lending.adapter.inbound.web.dto

import com.finaxis.platform.lending.SecurityKind
import com.finaxis.platform.lending.application.security.SecurityFinding
import io.swagger.v3.oas.annotations.media.Schema

/** Whether one kind of security is there. */
enum class SecurityState {
    /** It is. */
    MET,

    /** It is not; the reasons say why. */
    NOT_MET,

    /** The system cannot confirm this kind yet, so the application waits. */
    NOT_AVAILABLE,
}

/** The security a loan needs, kind by kind. */
data class LoanSecurityResponse(
    @field:Schema(description = "Whether every kind the product asks for is there.")
    val met: Boolean,
    @field:Schema(description = "One entry for each kind; empty when the product asks for none.")
    val security: List<SecurityFindingResponse>,
)

/** One kind of security. */
data class SecurityFindingResponse(
    val kind: SecurityKind,
    @field:Schema(description = "The part of the principal it covers, in percent.")
    val coverPercent: String,
    val state: SecurityState,
    @field:Schema(description = "Codes such as DEPOSITS_TOO_LOW.")
    val reasons: List<String>,
)

internal fun List<SecurityFinding>.toResponse(): LoanSecurityResponse =
    LoanSecurityResponse(
        met = all { it.met },
        security =
            map {
                SecurityFindingResponse(
                    kind = it.requirement.kind,
                    coverPercent = it.requirement.coverPercent.asNumber(),
                    state =
                        when {
                            !it.answered -> SecurityState.NOT_AVAILABLE
                            it.met -> SecurityState.MET
                            else -> SecurityState.NOT_MET
                        },
                    reasons = it.missing.sorted(),
                )
            },
    )

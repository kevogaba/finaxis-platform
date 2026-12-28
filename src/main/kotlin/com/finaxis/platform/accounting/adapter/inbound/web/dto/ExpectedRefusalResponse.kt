package com.finaxis.platform.accounting.adapter.inbound.web.dto

import com.finaxis.platform.accounting.application.ExpectedRefusal
import io.swagger.v3.oas.annotations.media.Schema

/** One refusal the act would answer with now: its problem `code` and `detail`. */
data class ExpectedRefusalResponse(
    @field:Schema(example = "accounting.fiscal_period_not_ended")
    val code: String,
    val detail: String,
)

/** Projects a refusal that a read tells of onto its public representation. */
fun ExpectedRefusal.toResponse() = ExpectedRefusalResponse(code, detail)

package com.finaxis.platform.accounting.adapter.inbound.web.dto

import io.swagger.v3.oas.annotations.media.Schema

/** What [RecordVersionRequest.rowVersion] means wherever an act may carry it. */
const val READ_VERSION_NOTE =
    "The `row_version` of the record the caller read. When given and the record has changed " +
        "since, the act is refused with 409; when omitted, the act is not checked."

/** Request payload of an act that takes no reason but may name the version the caller read. */
data class RecordVersionRequest(
    @field:Schema(description = READ_VERSION_NOTE)
    val rowVersion: Long? = null,
)

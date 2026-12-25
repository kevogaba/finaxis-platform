package com.finaxis.platform.member.adapter.outbound.persistence

import com.finaxis.platform.member.application.exit.ProductClearance
import tools.jackson.databind.json.JsonMapper

/**
 * `member_exit.clearance` as `[{"product": …, "reasons": […]}]`. Its own mapper, so that a change
 * to the API's or the application's JSON settings cannot change what a stored row means.
 */
internal object MemberExitClearanceCodec {
    private val mapper: JsonMapper = JsonMapper.builder().findAndAddModules().build()

    fun encode(clearance: List<ProductClearance>): String =
        mapper.writeValueAsString(
            clearance.map { mapOf("product" to it.product, "reasons" to it.reasons) },
        )

    fun decode(text: String): List<ProductClearance> =
        mapper.readTree(text).values().map { entry ->
            ProductClearance(
                entry["product"].asString(),
                entry["reasons"].values().map { it.asString() },
            )
        }
}

package com.finaxis.platform.lending.adapter.outbound.persistence

import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal

/** An amount is text, so that none passes through a floating-point number. */
internal fun ObjectNode.putNumber(
    name: String,
    value: BigDecimal,
): ObjectNode = put(name, value.toPlainString())

/** Leaves [name] out when there is nothing to say. */
internal fun ObjectNode.putIfStated(
    name: String,
    value: BigDecimal?,
): ObjectNode = apply { value?.let { putNumber(name, it) } }

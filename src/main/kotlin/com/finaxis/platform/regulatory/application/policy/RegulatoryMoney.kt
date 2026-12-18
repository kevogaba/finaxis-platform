package com.finaxis.platform.regulatory.application.policy

import java.math.BigDecimal
import java.util.Currency

/**
 * A money amount of a regulatory parameter, such as a minimum capital: the decimal amount and the
 * ISO 4217 currency it is stated in (the catalogue's `min_core_capital_amount`). No common money
 * type exists in the platform yet, so the policy API carries its own.
 */
data class RegulatoryMoney(
    /** The amount, with the scale the approved value states. */
    val amount: BigDecimal,
    /** The currency the amount is stated in. */
    val currency: Currency,
)

package com.finaxis.platform.creditrisk.application

/** A page of [items] out of [totalItems]. */
data class CreditRiskPage<T>(
    val items: List<T>,
    val totalItems: Long,
)

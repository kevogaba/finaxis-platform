package com.finaxis.platform.lending.application

/** A page of [items] out of [totalItems]. */
data class LendingPage<T>(
    val items: List<T>,
    val totalItems: Long,
)

package com.finaxis.platform.accounting.seed

/**
 * Version 2 of the starting charts (`V126`, #587): version 1 with the savings control account named
 * for what it holds, and beside it one for the deposits members cannot withdraw.
 */
internal object ChartTemplateSeedV2 {
    /** The accounts of [market]'s chart, in order. */
    fun accountsOf(market: String): List<ChartTemplateSeedV1.Account> =
        ChartTemplateSeedV1.accountsOf(market).flatMap { account ->
            if (account.control == "SAVINGS_DEPOSITS") {
                listOf(
                    account.copy(names = named(market, SAVINGS)),
                    account.copy(
                        code = MEMBER_DEPOSITS_CODES.getValue(market),
                        names = named(market, MEMBER_DEPOSITS),
                        control = "MEMBER_DEPOSITS",
                    ),
                )
            } else {
                listOf(account)
            }
        }

    /** The names of each language of [market]'s chart. */
    private fun named(
        market: String,
        names: Pair<String, String>,
    ): Map<String, String> =
        if (market == "TZ") {
            mapOf("en" to "${names.first} (control)", "sw" to "${names.second} (udhibiti)")
        } else {
            mapOf("en" to names.first)
        }

    private val SAVINGS = "Withdrawable savings" to "Akiba zinazotolewa"
    private val MEMBER_DEPOSITS =
        "Non-withdrawable member deposits" to "Amana za wanachama zisizotolewa"
    private val MEMBER_DEPOSITS_CODES = mapOf("TZ" to "200902", "KE" to "2.1.1.1.02")
}

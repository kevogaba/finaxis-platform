package com.finaxis.platform.member

import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** One dated entry of a holding, with the text a person typed on it, if any. */
data class MemberHoldingEntry(
    val date: LocalDate,
    /** The kind of entry, a stable name of the module that owns it. */
    val type: String,
    val amount: BigDecimal,
    val reason: String?,
) {
    override fun toString(): String = "MemberHoldingEntry(date=$date, type=$type)"
}

/**
 * One account a member holds in another module, with everything entered on it, or something asked
 * for the member that opened no account.
 */
data class MemberHolding(
    /** What is held, such as `SHARES`. */
    val kind: String,
    /** Null for what has no account. */
    val accountNumber: String?,
    val openedOn: LocalDate,
    val closedOn: LocalDate?,
    val currencyCode: String,
    val balance: BigDecimal,
    /** Oldest first. */
    val entries: List<MemberHoldingEntry>,
    /** Other text typed about the holding, such as why a correction was asked for. */
    val notes: List<String>,
) {
    override fun toString(): String = "MemberHolding(kind=$kind)"
}

/**
 * What another module holds of a member, for the export that answers an access request (ADR 0062
 * P15). Each module that keeps an account for a member implements it, or the export leaves the
 * account out. It asks no permission and joins the caller's snapshot.
 */
fun interface MemberHoldings {
    /**
     * Every account of [memberId], open or closed, oldest first, then what was asked for them and
     * touched no account. It never names another member.
     */
    fun of(
        organisationId: UUID,
        memberId: UUID,
    ): List<MemberHolding>
}

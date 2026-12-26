package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.shares.application.product.SharePage
import com.finaxis.platform.shares.domain.DividendAllocationStatus
import com.finaxis.platform.shares.domain.DividendPayoutRoute
import com.finaxis.platform.shares.domain.DividendSplit
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What one account held of a product: [sum] over the asked days, and on the last of them. */
data class HeldShares(
    val shareAccountId: UUID,
    val shareProductId: UUID,
    val currencyCode: String,
    val sum: BigDecimal,
    val atEnd: BigDecimal,
)

/** What one account earns under a run. */
data class NewDividendAllocation(
    val shareAccountId: UUID,
    val basisAmount: BigDecimal,
    val gross: BigDecimal,
)

/** One account's share of a dividend, with the account it belongs to. */
data class DividendAllocation(
    val id: UUID,
    val shareAccountId: UUID,
    val accountNumber: String,
    val memberId: UUID,
    val productCode: String,
    val currencyCode: String,
    val basisAmount: BigDecimal,
    val gross: BigDecimal,
    val status: DividendAllocationStatus,
    /** How the gross divides; null until it is posted. */
    val split: DividendSplit?,
    val journalEntryId: UUID?,
    val taxJournalEntryId: UUID?,
    /** Where it went; null while nothing of it was paid. */
    val payoutRoute: DividendPayoutRoute?,
)

/** Persistence port of `dividend_allocation` (`V106`) and of what it is worked out from. */
interface DividendAllocationStore {
    /**
     * What the accounts of [productIds] after [afterAccountId] (null for the first) held on
     * [dates], at most [limit] accounts in id order, empty ones included. A movement that was
     * reversed never counted, whenever that was.
     */
    fun held(
        organisationId: UUID,
        productIds: Set<UUID>,
        dates: List<LocalDate>,
        afterAccountId: UUID?,
        limit: Int,
    ): List<HeldShares>

    /** Whether shares were brought over from another system on a day after [date]. */
    fun openedAfter(
        organisationId: UUID,
        date: LocalDate,
    ): Boolean

    /** Inserts the [allocations] of the run [declaration] asks for. */
    fun insert(
        declaration: DividendDeclaration,
        allocations: List<NewDividendAllocation>,
    )

    /**
     * Makes the run [declaration] asks for the one that counts, with its [total]; false when it is
     * no longer a draft that asks for this run.
     */
    fun complete(
        declaration: DividendDeclaration,
        total: BigDecimal,
    ): Boolean

    /**
     * A page of the counting run of [declaration], or what went by [route], by account number.
     * `PAYABLE` is everything still owed, whether a part of it was paid or nothing.
     */
    fun page(
        declaration: DividendDeclaration,
        route: DividendPayoutRoute?,
        page: Int,
        size: Int,
    ): SharePage<DividendAllocation>
}

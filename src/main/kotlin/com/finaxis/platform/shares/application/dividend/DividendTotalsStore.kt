package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.shares.domain.DividendPayoutRoute
import java.math.BigDecimal

/** What some accounts come to together. */
data class DividendSum(
    val accounts: Long,
    val amount: BigDecimal,
)

/** What the counting run of a dividend divides into, over every account that earns. */
data class DividendDivision(
    val gross: DividendSum,
    val withholdingTax: BigDecimal,
    /** Null until the dividend is posted. */
    val arrearsToShares: BigDecimal?,
)

/** What a posted dividend paid by each route, and what the society still owes of it. */
data class DividendPaid(
    val byRoute: Map<DividendPayoutRoute, DividendSum>,
    val owed: DividendSum,
)

/** Persistence port of the sums over `dividend_allocation`; only the counting run is read. */
interface DividendTotalsStore {
    /**
     * What [declaration] comes to, taxed at [taxPercent] as its posting rounds it: account by
     * account, half up to [minorUnit] decimals.
     */
    fun split(
        declaration: DividendDeclaration,
        taxPercent: BigDecimal,
        minorUnit: Int,
    ): DividendDivision

    /** What of [declaration] was paid out; what bought a member's unpaid shares is not in it. */
    fun paid(declaration: DividendDeclaration): DividendPaid
}

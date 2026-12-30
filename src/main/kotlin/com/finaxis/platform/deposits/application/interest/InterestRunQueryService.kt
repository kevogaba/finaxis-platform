package com.finaxis.platform.deposits.application.interest

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.dayend.DayEndCheck
import com.finaxis.platform.common.dayend.DayEndChecks
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.DepositProductService
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.deposits.domain.InterestRunStatus
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** A day's interest as a person reads it: [posted] is what its journal says. */
data class InterestDay(
    val id: UUID,
    val branchId: UUID,
    val accruedOn: LocalDate,
    val status: InterestRunStatus,
    val accounts: Int,
    val posted: BigDecimal,
    val notTakenBack: BigDecimal,
    val currencyCode: String,
    val journalEntryId: UUID?,
) {
    override fun toString(): String = "InterestDay(id=$id)"
}

/** Reads `interest_accrual_run` (`V130`) for people; it takes no lock. */
interface InterestRunReader {
    /** A page of the days of one product, newest first. */
    fun page(
        scope: FamilyScope,
        productId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<InterestDay>

    /** How many products and branches have interest that is due and not paid. */
    fun unpaid(organisationId: UUID): Long
}

/** Reads the days a savings product's interest was worked out for (#592). */
@Service
class InterestRunQueryService(
    private val products: DepositProductService,
    private val runs: InterestRunReader,
) {
    /** A page of the days of [productId], newest first, for whoever may read the product. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(
        actor: DepositActor,
        policy: FamilyPolicy,
        productId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<InterestDay> {
        products.get(actor, policy, productId)
        requireValidPage(page, size)
        return runs.page(FamilyScope(actor.organisationId, policy.family), productId, page, size)
    }
}

/**
 * Says at the end of the day that interest is due and not paid, which happens while the regulatory
 * pack states no tax on it. It never holds the day: the member loses nothing by the wait.
 */
@Component
class InterestDayEndChecks(
    private val runs: InterestRunReader,
) : DayEndChecks {
    override fun of(
        organisationId: UUID,
        businessDate: LocalDate,
    ): List<DayEndCheck> =
        listOf(
            DayEndCheck(
                code = "savings_interest_paid",
                blocking = false,
                open = runs.unpaid(organisationId),
                detail =
                    "Products whose interest is due and not paid; it waits while the " +
                        "regulatory pack states no withholding tax.",
            ),
        )
}

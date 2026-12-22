package com.finaxis.platform.accounting.application.ledger

import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingLeg
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.UuidLockOrder
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The order in which a posting across branches takes its branch locks (#519, ADR 0061 B2 step 3).
 *
 * Asserted here and not in the integration suite, because a concurrent run cannot observe the
 * order: the branch locks are `FOR SHARE` and never block one another, so only the sequence of
 * the calls shows that every branch is checked in [UuidLockOrder] and not in the order the facts
 * happened to name them.
 */
class InterBranchLockOrderTests : PostingEngineTestFixture() {
    @Test
    fun `every branch of a posting across branches is checked in ascending id order`() {
        val inter = uuidV7()
        accounts.put(inter, GlAccountStatus.ACTIVE, designation = GlAccountDesignation.INTER_BRANCH)
        // The counterparts are named in descending order, so an implementation that checks them
        // in the order the facts give them would take them in the wrong order.
        val (low, high) = listOf(uuidV7(), uuidV7()).sortedWith(UuidLockOrder.COMPARATOR)
        val facts =
            listOf(
                FinancialFact("AMOUNT", MonetaryAmount(BigDecimal("100.00"), "KES")),
                FinancialFact(
                    "AMOUNT",
                    MonetaryAmount(BigDecimal("100.00"), "KES"),
                    branchId = high,
                ),
                FinancialFact(
                    "AMOUNT",
                    MonetaryAmount(BigDecimal("100.00"), "KES"),
                    branchId = low,
                ),
            )
        val legs =
            listOf(
                PostingLeg(
                    CREDIT_ACCOUNT,
                    PostingSide.CREDIT,
                    MonetaryAmount(BigDecimal("100.00"), "KES"),
                ),
                PostingLeg(
                    DEBIT_ACCOUNT,
                    PostingSide.DEBIT,
                    MonetaryAmount(BigDecimal("50.00"), "KES"),
                    branchId = high,
                ),
                PostingLeg(
                    DEBIT_ACCOUNT,
                    PostingSide.DEBIT,
                    MonetaryAmount(BigDecimal("50.00"), "KES"),
                    branchId = low,
                ),
            )

        val receipt = engine.post(request(financialFacts = facts), explicit(legs))

        val expected = listOf(BRANCH_ID, low, high)
        assertEquals(
            expected.toSet(),
            tenants.postabilityReads.toSet(),
            "the origin and both counterparts are checked",
        )
        assertEquals(
            UuidLockOrder.sorted(expected),
            tenants.postabilityReads.distinct(),
            "in ascending id order, whatever order the facts named them",
        )
        assertEquals(3, receipt.journals.size, "one journal per branch")
    }
}

package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.application.balances.AccountBalanceQuery
import com.finaxis.platform.accounting.application.balances.AccountBalanceReading
import com.finaxis.platform.accounting.application.ledger.FakeGlAccountStore
import com.finaxis.platform.accounting.application.ledger.FakeTenantLookup
import com.finaxis.platform.accounting.application.ledger.PostingEngineTestFixture
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.FiscalPeriodKey
import com.finaxis.platform.accounting.domain.FiscalPeriodSnapshot
import com.finaxis.platform.accounting.domain.FiscalPeriodStatus
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.support.PostingLockJournal
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The close condition of a posting across branches (#519, R5, ADR 0061 B2), with its reads
 * recorded: the check reads the one `INTER_BRANCH` account at the period's end, never the whole
 * chart (I1), and a tenant whose functional currency cannot be read fails the close rather than
 * passing it (M7).
 */
class InterBranchCloseCheckTests {
    private val organisationId = PostingEngineTestFixture.ORGANISATION_ID
    private val period =
        FiscalPeriodSnapshot(
            key = FiscalPeriodKey(organisationId, uuidV7()),
            startDate = LocalDate.of(2026, 8, 1),
            endDate = LocalDate.of(2026, 8, 31),
            status = FiscalPeriodStatus.OPEN,
        )
    private val accounts = FakeGlAccountStore(PostingLockJournal())
    private val tenants = FakeTenantLookup()
    private val reads = mutableListOf<Triple<UUID, UUID?, LocalDate>>()
    private var net = BigDecimal.ZERO
    private val balances =
        AccountBalanceQuery { _, accountId, branchId, asOfDate ->
            reads += Triple(accountId, branchId, asOfDate)
            AccountBalanceReading(net, net, null, null)
        }
    private val check = LedgerInterBranchCloseCheck(accounts, tenants, balances)
    private val inter = uuidV7()

    init {
        accounts.put(inter, GlAccountStatus.ACTIVE, designation = GlAccountDesignation.INTER_BRANCH)
    }

    @Test
    fun `the close reads only the inter-branch account, at the period's end, over every branch`() {
        check.requireNetZero(period)

        assertEquals(listOf(Triple<UUID, UUID?, LocalDate>(inter, null, period.endDate)), reads)
    }

    @Test
    fun `an inter-branch account that does not net to zero refuses the close`() {
        net = BigDecimal("1.00")

        val error = assertFailsWith<ConflictException> { check.requireNetZero(period) }

        assertEquals(PostingErrorCodes.INTER_BRANCH_NOT_ZERO, error.code)
    }

    @Test
    fun `a tenant with no inter-branch account has nothing to net, and no read`() {
        accounts.remove(inter)

        check.requireNetZero(period)

        assertTrue(reads.isEmpty())
    }

    @Test
    fun `a functional currency that cannot be read fails the close rather than passing it`() {
        tenants.functionalCurrency = null

        assertFailsWith<IllegalStateException> { check.requireNetZero(period) }
        assertTrue(reads.isEmpty(), "the balance is not read for a tenant it cannot judge")
    }
}

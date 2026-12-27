package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.balances.LedgerPositionQuery
import com.finaxis.platform.accounting.application.balances.TransactionCurrencyPositionQuery
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.support.FakePostableTenants
import com.finaxis.platform.common.application.ConflictException
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Every branch of the deactivation preconditions, each collaborator replaced by a fake so one
 * condition can be made to fail in isolation (#368, COA-07, PST-08). The database-backed behaviour,
 * and the locking that makes these answers the ones deactivation decides on, is
 * `GlAccountLifecycleIntegrationTests` and `GlAccountDeactivationRaceIntegrationTests`.
 */
class GlAccountDeactivationPolicyTests {
    private val accounts = FakeStore()
    private val ledger = FakePositions()
    private val transactionLedger = FakeTransactionPositions()

    @Test
    fun `an account with nothing in flight and a zero balance may be deactivated`() {
        // The positive control: every other assertion here is a refusal, and all of them hold for
        // a policy that refuses everything.
        policy().requireDeactivatable(account())

        assertEquals(listOf(ACCOUNT), ledger.reads.map { it.accountId })
    }

    @Test
    fun `an account named by an approved posting rule version is refused`() {
        accounts.ruleLegs = true

        assertEquals(RULE_CODE, refusal())
    }

    @Test
    fun `an account with a live child is refused, and its inactive children are not live`() {
        accounts.liveChildren = true

        assertEquals(PostingErrorCodes.GL_ACCOUNT_HAS_CHILDREN, refusal())

        accounts.liveChildren = false
        // `hasChildren` is the identity freeze's question, and a withdrawn child alone must not
        // answer deactivation's: the probe asked has to be the live-children one.
        accounts.anyChildren = true
        policy().requireDeactivatable(account())
    }

    @Test
    fun `an account named by an open manual journal draft is refused`() {
        accounts.openDrafts = true

        assertEquals(PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_DRAFTS, refusal())
    }

    @Test
    fun `any series with a balance is an open position, however many there are`() {
        listOf(1, 2, 7).forEach { open ->
            ledger.openSeries = open

            val failure =
                assertFailsWith<ConflictException> { policy().requireDeactivatable(account()) }

            assertEquals(PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_POSITION, failure.code, "$open")
            assertTrue(
                "$open branch and currency" in failure.safeDetail,
                "the detail names how many series are open: ${failure.safeDetail}",
            )
        }
    }

    @Test
    fun `an account with no open series is not an open position`() {
        ledger.openSeries = 0

        policy().requireDeactivatable(account())
    }

    @Test
    fun `the series are read for this tenant's account, across every date`() {
        policy().requireDeactivatable(account())

        val read = ledger.reads.single()
        assertEquals(ORG, read.organisationId)
        assertEquals(ACCOUNT, read.accountId)
        assertEquals(
            GlAccountDeactivationPolicy.ALL_LINES_AS_OF,
            read.asOfDate,
            "no line may be dated after the date the balance is taken at",
        )
        assertTrue(
            read.asOfDate.isAfter(LocalDate.of(2100, 1, 1)),
            "the as-of date stands for 'every line', so it is far beyond any posting date",
        )
    }

    @Test
    fun `the cheap probes run first, and the ledger is not read once one has refused`() {
        listOf(
            { accounts.ruleLegs = true },
            { accounts.liveChildren = true },
            { accounts.openDrafts = true },
        ).forEach { arrange ->
            accounts.reset()
            arrange()

            refusal()

            assertTrue(ledger.reads.isEmpty(), "the balance read is the last question asked")
        }
    }

    @Test
    fun `each probe is asked about this tenant's account only`() {
        policy().requireDeactivatable(account())

        assertEquals(
            listOf(ORG to ACCOUNT),
            accounts.asked.distinct(),
            "every store probe carries the tenant and the account and nothing else",
        )
    }

    @Test
    fun `an account in the functional currency is never asked its transaction-currency position`() {
        transactionLedger.openSeries = 1

        policy().requireDeactivatable(account())

        assertTrue(
            transactionLedger.reads.isEmpty(),
            "a KES account has one position, read already",
        )
    }

    @Test
    fun `a foreign account with a balance in its own currency is refused`() {
        // ADR 0050 decision 10: a USD account whose functional series are all zero can still hold
        // USD, the case of a functional balance cleared by an FX difference posted elsewhere.
        transactionLedger.openSeries = 2

        val failure =
            assertFailsWith<ConflictException> {
                policy().requireDeactivatable(account().copy(currencyCode = "USD"))
            }

        assertEquals(PostingErrorCodes.GL_ACCOUNT_HAS_OPEN_POSITION, failure.code)
        assertTrue("USD balance in 2" in failure.safeDetail, failure.safeDetail)
        assertEquals(listOf(ORG to ACCOUNT), transactionLedger.reads)
    }

    @Test
    fun `a foreign account is asked its own currency only once its functional series are closed`() {
        ledger.openSeries = 1
        transactionLedger.openSeries = 1

        val failure =
            assertFailsWith<ConflictException> {
                policy().requireDeactivatable(account().copy(currencyCode = "USD"))
            }

        assertTrue("branch and currency" in failure.safeDetail, failure.safeDetail)
        assertTrue(transactionLedger.reads.isEmpty(), "the functional refusal comes first")

        ledger.openSeries = 0
        transactionLedger.openSeries = 0
        policy().requireDeactivatable(account().copy(currencyCode = "USD"))
        assertEquals(listOf(ORG to ACCOUNT), transactionLedger.reads)
    }

    @Test
    fun `the FX-rounding account is refused before any probe is asked`() {
        val failure =
            assertFailsWith<ConflictException> {
                policy().requireDeactivatable(
                    account().copy(designation = GlAccountDesignation.FX_ROUNDING),
                )
            }

        assertEquals(PostingErrorCodes.FX_ROUNDING_ACCOUNT_IN_USE, failure.code)
        assertTrue("1010" in failure.safeDetail, failure.safeDetail)
        assertTrue(accounts.asked.isEmpty(), "the designation is the first question")
        assertTrue(ledger.reads.isEmpty(), "and the balance is never read")
    }

    @Test
    fun `the inter-branch account is refused before any probe is asked`() {
        val failure =
            assertFailsWith<ConflictException> {
                policy().requireDeactivatable(
                    account().copy(designation = GlAccountDesignation.INTER_BRANCH),
                )
            }

        assertEquals(PostingErrorCodes.INTER_BRANCH_ACCOUNT_IN_USE, failure.code)
        assertTrue("1010" in failure.safeDetail, failure.safeDetail)
        assertTrue(accounts.asked.isEmpty(), "the designation is the first question")
        assertTrue(ledger.reads.isEmpty(), "and the balance is never read")
    }

    @Test
    fun `the statutory reserve account is refused before any probe is asked`() {
        val failure =
            assertFailsWith<ConflictException> {
                policy().requireDeactivatable(
                    account().copy(designation = GlAccountDesignation.STATUTORY_RESERVE),
                )
            }

        assertEquals(PostingErrorCodes.STATUTORY_RESERVE_ACCOUNT_IN_USE, failure.code)
        assertTrue("1010" in failure.safeDetail, failure.safeDetail)
        assertTrue(accounts.asked.isEmpty(), "the designation is the first question")
        assertTrue(ledger.reads.isEmpty(), "and the balance is never read")
    }

    @Test
    fun `the accounts payments clear through are refused before any probe is asked`() {
        mapOf(
            GlAccountDesignation.RECEIPTS_CLEARING to
                PostingErrorCodes.RECEIPTS_CLEARING_ACCOUNT_IN_USE,
            GlAccountDesignation.PAYOUTS_CLEARING to
                PostingErrorCodes.PAYOUTS_CLEARING_ACCOUNT_IN_USE,
            GlAccountDesignation.CASH_OVER_SHORT to
                PostingErrorCodes.CASH_OVER_SHORT_ACCOUNT_IN_USE,
        ).forEach { (designation, code) ->
            val failure =
                assertFailsWith<ConflictException> {
                    policy().requireDeactivatable(account().copy(designation = designation))
                }

            assertEquals(code, failure.code)
        }
        assertTrue(accounts.asked.isEmpty(), "the designation is the first question")
    }

    private fun account() =
        GlAccount(
            id = ACCOUNT,
            organisationId = ORG,
            code = AccountCode("1010"),
            name = "Cash",
            accountClass = AccountClass.ASSET,
            usage = AccountUsage.POSTABLE,
            status = GlAccountStatus.ACTIVE,
            currencyCode = "KES",
        )

    private fun refusal(): String =
        assertFailsWith<ConflictException> { policy().requireDeactivatable(account()) }.code

    private fun policy() =
        GlAccountDeactivationPolicy(accounts, ledger, transactionLedger, FakePostableTenants("KES"))

    /** The per-branch transaction-currency position read, with the accounts it was asked about. */
    private class FakeTransactionPositions : TransactionCurrencyPositionQuery {
        var openSeries: Int = 0
        val reads = mutableListOf<Pair<UUID, UUID>>()

        override fun openTransactionCurrencySeries(
            organisationId: UUID,
            accountId: UUID,
        ): Int {
            reads += organisationId to accountId
            return openSeries
        }
    }

    /** The per-series position read, with what it was asked. */
    private class FakePositions : LedgerPositionQuery {
        var openSeries: Int = 0
        val reads = mutableListOf<Read>()

        override fun openSeriesAsOf(
            organisationId: UUID,
            accountId: UUID,
            asOfDate: LocalDate,
        ): Int {
            reads += Read(organisationId, accountId, asOfDate)
            return openSeries
        }
    }

    private data class Read(
        val organisationId: UUID,
        val accountId: UUID,
        val asOfDate: LocalDate,
    )

    /**
     * The chart, answering only the four questions the policy asks and refusing every other.
     * [asked] records every probe's tenant and account.
     */
    private class FakeStore : GlAccountStore {
        override fun hasLiveAccounts(organisationId: UUID): Boolean = false

        override fun findByCodes(
            organisationId: UUID,
            codes: Set<String>,
        ): Map<String, GlAccount> =
            codes
                .mapNotNull {
                    findByCode(organisationId, AccountCode.of(it))
                }.associateBy { it.code.value }

        override fun findByIds(
            organisationId: UUID,
            ids: Set<UUID>,
        ): Map<UUID, GlAccount> =
            ids.mapNotNull { findById(organisationId, it) }.associateBy { it.id }

        var ruleLegs = false
        var liveChildren = false
        var anyChildren = false
        var openDrafts = false
        val asked = mutableListOf<Pair<UUID, UUID>>()

        fun reset() {
            ruleLegs = false
            liveChildren = false
            anyChildren = false
            openDrafts = false
            asked.clear()
        }

        override fun hasActivePostingRuleLegs(
            organisationId: UUID,
            accountId: UUID,
        ) = probe(organisationId, accountId, ruleLegs)

        override fun isMappedByApprovedSet(
            organisationId: UUID,
            accountId: UUID,
        ) = false

        override fun hasLiveChildren(
            organisationId: UUID,
            accountId: UUID,
        ) = probe(organisationId, accountId, liveChildren)

        override fun hasOpenManualJournalLines(
            organisationId: UUID,
            accountId: UUID,
        ) = probe(organisationId, accountId, openDrafts)

        override fun hasChildren(
            organisationId: UUID,
            accountId: UUID,
        ) = anyChildren

        private fun probe(
            organisationId: UUID,
            accountId: UUID,
            answer: Boolean,
        ): Boolean {
            asked += organisationId to accountId
            return answer
        }

        override fun findById(
            organisationId: UUID,
            accountId: UUID,
        ): GlAccount? = unused()

        override fun findByCode(
            organisationId: UUID,
            code: AccountCode,
        ): GlAccount? = unused()

        override fun findControlAccountFor(
            organisationId: UUID,
            kind: ControlSubledgerKind,
            currencyCode: String,
        ): GlAccount? = unused()

        override fun findDesignated(
            organisationId: UUID,
            designation: GlAccountDesignation,
        ): GlAccount? = unused()

        override fun ancestorsOf(
            organisationId: UUID,
            accountId: UUID,
        ): List<GlAccount> = unused()

        override fun subtreeHeightOf(
            organisationId: UUID,
            accountId: UUID,
        ): Int = unused()

        override fun lockForStateChange(
            organisationId: UUID,
            accountId: UUID,
        ): GlAccount? = unused()

        override fun lockForPosting(
            organisationId: UUID,
            accountId: UUID,
        ): GlAccount? = unused()

        override fun hasJournalLines(
            organisationId: UUID,
            accountId: UUID,
        ): Boolean = unused()

        override fun hasRevaluationLines(
            organisationId: UUID,
            accountId: UUID,
        ): Boolean = unused()

        override fun list(
            organisationId: UUID,
            afterCode: AccountCode?,
            pageSize: Int,
            filter: GlAccountFilter,
        ): GlAccountPage = unused()

        private fun unused(): Nothing = error("the deactivation policy does not ask this")
    }

    private companion object {
        val ORG: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val ACCOUNT: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
        const val RULE_CODE = "accounting.gl_account_referenced_by_active_rule"
    }
}

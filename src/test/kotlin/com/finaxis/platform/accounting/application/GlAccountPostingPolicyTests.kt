package com.finaxis.platform.accounting.application

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.common.application.InvalidOperationException
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * Posting eligibility, and the error code it finally raises.
 *
 * `accounting.account_not_postable` was published by issue #31 as part of the module's public
 * contract and nothing had ever thrown it. These are the first assertions that it is reachable —
 * which matters, because a published error code no code path can produce is a contract a client
 * writes a branch for and never enters.
 */
class GlAccountPostingPolicyTests {
    @Test
    fun `an active postable account is accepted`() {
        // The positive control: every other assertion here is a rejection.
        GlAccountPostingPolicy.requirePostable(account())
        GlAccountPostingPolicy.requireManualPostingAllowed(
            account().copy(manualPostingAllowed = true),
        )
    }

    @Test
    fun `a header account is refused with the published code`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                GlAccountPostingPolicy.requirePostable(account().copy(usage = AccountUsage.HEADER))
            }

        assertEquals(PostingErrorCodes.ACCOUNT_NOT_POSTABLE, failure.code)
    }

    @Test
    fun `every non-active status is refused`() {
        listOf(
            GlAccountStatus.DRAFT,
            GlAccountStatus.PENDING_APPROVAL,
            GlAccountStatus.INACTIVE,
        ).forEach { status ->
            val failure =
                assertFailsWith<InvalidOperationException>("$status must not be postable") {
                    GlAccountPostingPolicy.requirePostable(account().copy(status = status))
                }
            assertEquals(PostingErrorCodes.ACCOUNT_NOT_POSTABLE, failure.code)
        }
    }

    @Test
    fun `a reversal may take back lines from an account deactivated since`() {
        // #357: a reversal mirrors lines that already exist, so INACTIVE is admitted for it alone.
        GlAccountPostingPolicy.requireReversible(account())
        GlAccountPostingPolicy.requireReversible(account().copy(status = GlAccountStatus.INACTIVE))
    }

    @Test
    fun `a reversal still refuses a header account and one that was never approved`() {
        listOf(
            account().copy(usage = AccountUsage.HEADER),
            account().copy(status = GlAccountStatus.DRAFT),
            account().copy(status = GlAccountStatus.PENDING_APPROVAL),
        ).forEach { candidate ->
            val failure =
                assertFailsWith<InvalidOperationException>("$candidate must not be reversible") {
                    GlAccountPostingPolicy.requireReversible(candidate)
                }
            assertEquals(PostingErrorCodes.ACCOUNT_NOT_POSTABLE, failure.code)
        }
    }

    @Test
    fun `a manual entry needs the account to have opted in`() {
        // manual_posting_allowed defaults to false in the schema, so this is the ordinary case for
        // an account fed by a posting rule or a subsidiary ledger rather than an unusual one.
        val failure =
            assertFailsWith<InvalidOperationException> {
                GlAccountPostingPolicy.requireManualPostingAllowed(account())
            }

        assertEquals(PostingErrorCodes.ACCOUNT_NOT_POSTABLE, failure.code)
    }

    @Test
    fun `a manual entry into an inactive account fails on postability first`() {
        // Guards requireManualPostingAllowed against being written as a bare flag check, which
        // would let a manual journal into a deactivated account that happened to have opted in.
        val failure =
            assertFailsWith<InvalidOperationException> {
                GlAccountPostingPolicy.requireManualPostingAllowed(
                    account().copy(status = GlAccountStatus.INACTIVE, manualPostingAllowed = true),
                )
            }

        assertEquals(PostingErrorCodes.ACCOUNT_NOT_POSTABLE, failure.code)
    }

    @Test
    fun `the inter-branch account admits a reversal and no other entry type`() {
        val interBranch =
            account().copy(designation = GlAccountDesignation.INTER_BRANCH)

        GlAccountPostingPolicy.requireAdmitsEntryType(interBranch, JournalEntryType.REVERSAL)
        for (entryType in JournalEntryType.entries.filter { it != JournalEntryType.REVERSAL }) {
            val failure =
                assertFailsWith<InvalidOperationException>("$entryType") {
                    GlAccountPostingPolicy.requireAdmitsEntryType(interBranch, entryType)
                }
            assertEquals(PostingErrorCodes.INTER_BRANCH_ACCOUNT_RESTRICTED, failure.code)
        }
        // An ordinary account admits every entry type, as before.
        JournalEntryType.entries.forEach {
            GlAccountPostingPolicy.requireAdmitsEntryType(account(), it)
        }
    }

    @Test
    fun `the revaluation and realised accounts admit an opening journal and refuse a manual one`() {
        // R5 (#520, ADR 0061 B4 and B6): a batch opens both accounts, while a manual journal and a
        // posting rule stay refused for them, as before.
        val restricted =
            listOf(
                GlAccountDesignation.FX_REVALUATION to
                    PostingErrorCodes.FX_REVALUATION_ACCOUNT_RESTRICTED,
                GlAccountDesignation.FX_REALISED to
                    PostingErrorCodes.FX_REALISED_ACCOUNT_RESTRICTED,
            )
        for ((designation, code) in restricted) {
            val designated = account().copy(designation = designation)

            GlAccountPostingPolicy.requireAdmitsEntryType(designated, JournalEntryType.OPENING)
            val failure =
                assertFailsWith<InvalidOperationException>("$designation") {
                    GlAccountPostingPolicy.requireAdmitsEntryType(
                        designated,
                        JournalEntryType.MANUAL,
                    )
                }
            assertEquals(code, failure.code)
        }
    }

    @Test
    fun `retained earnings admits only a close, an appropriation, an opening or a reversal`() {
        assertAdmitsOnly(
            GlAccountDesignation.RETAINED_EARNINGS,
            setOf(
                JournalEntryType.CLOSING,
                JournalEntryType.APPROPRIATION,
                JournalEntryType.OPENING,
                JournalEntryType.REVERSAL,
            ),
            PostingErrorCodes.RETAINED_EARNINGS_ACCOUNT_RESTRICTED,
        )
    }

    @Test
    fun `the statutory reserve admits only an appropriation, an opening or a reversal`() {
        assertAdmitsOnly(
            GlAccountDesignation.STATUTORY_RESERVE,
            setOf(
                JournalEntryType.APPROPRIATION,
                JournalEntryType.OPENING,
                JournalEntryType.REVERSAL,
            ),
            PostingErrorCodes.STATUTORY_RESERVE_ACCOUNT_RESTRICTED,
        )
    }

    private fun assertAdmitsOnly(
        designation: GlAccountDesignation,
        admitted: Set<JournalEntryType>,
        code: String,
    ) {
        val designated = account().copy(designation = designation)
        for (entryType in JournalEntryType.entries) {
            if (entryType in admitted) {
                GlAccountPostingPolicy.requireAdmitsEntryType(designated, entryType)
                continue
            }
            val failure =
                assertFailsWith<InvalidOperationException>("$entryType") {
                    GlAccountPostingPolicy.requireAdmitsEntryType(designated, entryType)
                }
            assertEquals(code, failure.code, "$entryType")
        }
    }

    private fun account() =
        GlAccount(
            id = UUID.randomUUID(),
            organisationId = UUID.randomUUID(),
            code = AccountCode("1010"),
            name = "Cash",
            accountClass = AccountClass.ASSET,
            usage = AccountUsage.POSTABLE,
            status = GlAccountStatus.ACTIVE,
            currencyCode = "KES",
        )
}

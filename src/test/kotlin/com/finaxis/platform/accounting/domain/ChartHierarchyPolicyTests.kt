package com.finaxis.platform.accounting.domain

import com.finaxis.platform.common.application.InvalidOperationException
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The structural rules, as pure functions over values.
 *
 * No database and no Spring: every rule in [ChartHierarchyPolicy] is a statement about arguments
 * the caller already holds, which is what makes the two cases a row-local constraint cannot
 * express — a cycle longer than one hop, and a depth bound — testable at all.
 */
class ChartHierarchyPolicyTests {
    @Test
    fun `a header parent of the same class and tenant is assignable`() {
        // The positive control. Every other assertion here is a rejection, and all of them hold
        // for a policy that rejects everything.
        ChartHierarchyPolicy.requireAssignableParent(child(), header(), emptyList())
    }

    @Test
    fun `an account cannot be its own parent`() {
        val account = header()

        val failure =
            assertFailsWith<InvalidOperationException> {
                ChartHierarchyPolicy.requireAssignableParent(account, account, emptyList())
            }

        assertEquals(ChartHierarchyPolicy.CYCLE, failure.code)
    }

    @Test
    fun `a cycle longer than one hop is rejected`() {
        // The case chk_gl_account_not_own_parent cannot see. Re-parenting A under its own
        // grandchild is legal to every row-local constraint and would detach the subtree from the
        // chart entirely, so the walk that renders a trial balance would never reach it.
        val root = header(code = "1000")
        val grandchild = header(code = "1200")

        val failure =
            assertFailsWith<InvalidOperationException> {
                ChartHierarchyPolicy.requireAssignableParent(
                    root,
                    grandchild,
                    listOf(header(code = "1100"), root),
                )
            }

        assertEquals(ChartHierarchyPolicy.CYCLE, failure.code)
    }

    @Test
    fun `a postable account cannot be a parent`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                ChartHierarchyPolicy.requireAssignableParent(
                    child(),
                    child(code = "1010"),
                    emptyList(),
                )
            }

        assertEquals(ChartHierarchyPolicy.INVALID_PARENT, failure.code)
    }

    @Test
    fun `a parent in another organisation is rejected`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                ChartHierarchyPolicy.requireAssignableParent(
                    child(),
                    header().copy(organisationId = OTHER_ORGANISATION),
                    emptyList(),
                )
            }

        assertEquals(ChartHierarchyPolicy.INVALID_PARENT, failure.code)
    }

    @Test
    fun `a child must share its parent's account class`() {
        // Without this a subtree can mix classes, and every rollup over it sums assets into
        // liabilities while each individual row still satisfies its own CHECK.
        val failure =
            assertFailsWith<InvalidOperationException> {
                ChartHierarchyPolicy.requireAssignableParent(
                    child().copy(accountClass = AccountClass.LIABILITY),
                    header(),
                    emptyList(),
                )
            }

        assertEquals(ChartHierarchyPolicy.CLASS_MISMATCH, failure.code)
    }

    @Test
    fun `the chart is bounded at MAX_DEPTH levels`() {
        val deepestLegalChain = List(ChartHierarchyPolicy.MAX_DEPTH - 2) { header(code = "h$it") }
        ChartHierarchyPolicy.requireAssignableParent(child(), header(), deepestLegalChain)

        val failure =
            assertFailsWith<InvalidOperationException> {
                ChartHierarchyPolicy.requireAssignableParent(
                    child(),
                    header(),
                    deepestLegalChain + header(code = "one-too-many"),
                )
            }

        assertEquals(ChartHierarchyPolicy.TOO_DEEP, failure.code)
    }

    @Test
    fun `a parent that is not active is refused whatever it is otherwise`() {
        // #368 (COA-09): an unapproved header has not been reviewed, and a withdrawn one is out of
        // service, so neither may shape the statement nesting of an account placed under it.
        listOf(
            GlAccountStatus.DRAFT,
            GlAccountStatus.PENDING_APPROVAL,
            GlAccountStatus.INACTIVE,
        ).forEach { status ->
            val failure =
                assertFailsWith<InvalidOperationException>("a $status parent must be refused") {
                    ChartHierarchyPolicy.requireAssignableParent(
                        child(),
                        header().copy(status = status),
                        emptyList(),
                    )
                }

            assertEquals(ChartHierarchyPolicy.PARENT_NOT_ACTIVE, failure.code, "$status")
        }
    }

    @Test
    fun `the parent's status is judged after its usage`() {
        // The order of the checks is part of the contract: the caller sees the first rule a
        // placement breaks, and "only a header can be a parent" is the more basic of the two.
        val failure =
            assertFailsWith<InvalidOperationException> {
                ChartHierarchyPolicy.requireAssignableParent(
                    child(),
                    child(code = "1011").copy(status = GlAccountStatus.DRAFT),
                    emptyList(),
                )
            }

        assertEquals(ChartHierarchyPolicy.INVALID_PARENT, failure.code)
    }

    @Test
    fun `moving a subtree counts its own height against the depth bound`() {
        // Half of the bound is the subtree being moved: re-parenting a three-level subtree under a
        // chain that leaves room for two would leave its leaf past MAX_DEPTH, and the recursive
        // descent is itself capped there, so the ancestry would silently stop short of the root.
        val parentChain = List(ChartHierarchyPolicy.MAX_DEPTH - 4) { header(code = "h$it") }

        ChartHierarchyPolicy.requireAssignableParent(
            header(code = "9000"),
            header(),
            parentChain,
            subtreeHeightOfChild = 3,
        )
        val failure =
            assertFailsWith<InvalidOperationException> {
                ChartHierarchyPolicy.requireAssignableParent(
                    header(code = "9000"),
                    header(),
                    parentChain,
                    subtreeHeightOfChild = 4,
                )
            }

        assertEquals(ChartHierarchyPolicy.TOO_DEEP, failure.code)
    }

    @Test
    fun `a structural change is refused once the account has children`() {
        val current = header()
        val renamed = current.copy(code = AccountCode("1001"))

        ChartHierarchyPolicy.requireStructurallyMutable(current, renamed, hasChildren = false)

        val failure =
            assertFailsWith<InvalidOperationException> {
                ChartHierarchyPolicy.requireStructurallyMutable(
                    current,
                    renamed,
                    hasChildren = true,
                )
            }

        assertEquals(ChartHierarchyPolicy.IMMUTABLE, failure.code)
    }

    @Test
    fun `a non-identity change is allowed even with children`() {
        // Guards the rule above against being written as "an account with children is frozen",
        // which would make renaming a header account for a typo impossible.
        val current = header()

        ChartHierarchyPolicy.requireStructurallyMutable(
            current,
            current.copy(name = "Assets (renamed)", description = "clarified"),
            hasChildren = true,
        )
    }

    @Test
    fun `the parent is not part of an account's identity`() {
        // Position is frozen by the account's state - ChartOfAccountsService.requireAmendable,
        // POSITION_FROZEN, once it leaves DRAFT (#368) - and not by whether it has children, so
        // this rule must not refuse a move as well: the identity triple is code, class and usage.
        // It also keeps requireAssignableParent's cycle branch reachable by any caller that does
        // move an account with a subtree, which the service no longer does but an import might.
        val current = header()

        ChartHierarchyPolicy.requireStructurallyMutable(
            current,
            current.copy(parentAccountId = UUID.randomUUID()),
            hasChildren = true,
        )
    }

    private fun header(code: String = "1000") =
        GlAccount(
            id = UUID.randomUUID(),
            organisationId = ORGANISATION,
            code = AccountCode(code),
            name = "Assets",
            accountClass = AccountClass.ASSET,
            usage = AccountUsage.HEADER,
            status = GlAccountStatus.ACTIVE,
            currencyCode = "KES",
        )

    private fun child(code: String = "1010") =
        GlAccount(
            id = UUID.randomUUID(),
            organisationId = ORGANISATION,
            code = AccountCode(code),
            name = "Cash",
            accountClass = AccountClass.ASSET,
            usage = AccountUsage.POSTABLE,
            status = GlAccountStatus.ACTIVE,
            currencyCode = "KES",
        )

    private companion object {
        val ORGANISATION: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")
        val OTHER_ORGANISATION: UUID = UUID.fromString("22222222-2222-2222-2222-222222222222")
    }
}

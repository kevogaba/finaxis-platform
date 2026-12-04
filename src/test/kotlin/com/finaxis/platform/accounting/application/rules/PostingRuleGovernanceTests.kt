package com.finaxis.platform.accounting.application.rules

import com.finaxis.platform.accounting.AccountingBusinessDateLookup
import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.PostingRule
import com.finaxis.platform.accounting.domain.PostingRuleSelector
import com.finaxis.platform.accounting.domain.PostingRuleVersion
import com.finaxis.platform.accounting.domain.PostingRuleVersionStatus
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The two governance guards that used to fail open or misreport (#393).
 *
 * `requireNoSelectorOverlap` is handed the rules of the event the approval locked; the version's
 * own rule is always among them, because the service locks the event of that very rule. A rule
 * missing from the set is therefore a defect in the caller, and the guard must refuse rather than
 * return as if nothing could tie - which is what it did. `requireMayCancelSomeVersion` must name
 * the code the caller actually lacks: an author holding `posting_rule.update` without its view was
 * told `posting_rule.approve` was missing, because the first refusal was swallowed whatever it
 * named.
 */
class PostingRuleGovernanceTests {
    private val rules: PostingRuleStore = mock()
    private val makers: PostingRuleVersionMakerResolver = mock()
    private val businessDates: AccountingBusinessDateLookup = mock()
    private val permissions: AccountingPermissionGuard = mock()
    private val controls: AccountingControls = mock()
    private val governance =
        PostingRuleGovernance(rules, makers, businessDates, permissions, controls)

    @Test
    fun `a version whose rule is not among the locked rules is a defect, not a pass`() {
        val other = rule("OTHER")

        val failure =
            assertFailsWith<IllegalStateException> {
                governance.requireNoSelectorOverlap(ORGANISATION_ID, version(), listOf(other))
            }

        assertTrue(
            failure.message.orEmpty().contains("not among the rules locked"),
            "the refusal names the broken precondition: ${failure.message}",
        )
        verifyNoInteractions(rules)
    }

    @Test
    fun `an author missing the view behind update is told the view, not approve`() {
        // The guard names the mutation first (ADR 0030): an author holding update but not its
        // view is refused update's check on the view, and approve's check on approve itself.
        refuse(AccountingPermissions.POSTING_RULE_UPDATE, missing = POSTING_RULE_VIEW)
        refuse(
            AccountingPermissions.POSTING_RULE_APPROVE,
            missing = AccountingPermissions.POSTING_RULE_APPROVE,
        )

        val failure =
            assertFailsWith<MissingPermissionException> {
                governance.requireMayCancelSomeVersion(command())
            }

        assertEquals(POSTING_RULE_VIEW, failure.permissionCode)
    }

    @Test
    fun `a caller holding update with its view needs nothing more`() {
        governance.requireMayCancelSomeVersion(command())

        verify(permissions, never()).requireTenantPermission(
            any(),
            any(),
            eq(AccountingPermissions.POSTING_RULE_APPROVE),
        )
    }

    @Test
    fun `without update a caller falls back to approve, and is told approve if both are missing`() {
        refuse(
            AccountingPermissions.POSTING_RULE_UPDATE,
            missing = AccountingPermissions.POSTING_RULE_UPDATE,
        )
        refuse(
            AccountingPermissions.POSTING_RULE_APPROVE,
            missing = AccountingPermissions.POSTING_RULE_APPROVE,
        )

        val failure =
            assertFailsWith<MissingPermissionException> {
                governance.requireMayCancelSomeVersion(command())
            }

        assertEquals(AccountingPermissions.POSTING_RULE_APPROVE, failure.permissionCode)
    }

    @Test
    fun `a checker without update is admitted by approve`() {
        refuse(
            AccountingPermissions.POSTING_RULE_UPDATE,
            missing = AccountingPermissions.POSTING_RULE_UPDATE,
        )

        governance.requireMayCancelSomeVersion(command())
    }

    private fun refuse(
        code: String,
        missing: String,
    ) {
        doAnswer { throw MissingPermissionException(missing) }
            .whenever(permissions)
            .requireTenantPermission(any(), any(), eq(code))
    }

    private fun command() = PostingRuleVersionTransitionCommand(ORGANISATION_ID, ACTOR_ID, uuidV7())

    private fun rule(code: String) =
        PostingRule(
            id = uuidV7(),
            organisationId = ORGANISATION_ID,
            code = code,
            name = code,
            description = null,
            selector = PostingRuleSelector(eventCode = "SAVINGS_DEPOSIT"),
        )

    private fun version() =
        PostingRuleVersion(
            id = uuidV7(),
            organisationId = ORGANISATION_ID,
            ruleId = uuidV7(),
            versionNumber = 1,
            status = PostingRuleVersionStatus.PENDING_APPROVAL,
            effectiveFrom = LocalDate.of(2026, 1, 1),
            effectiveTo = null,
            description = null,
        )

    private companion object {
        val ORGANISATION_ID = uuidV7()
        val ACTOR_ID = uuidV7()
        const val POSTING_RULE_VIEW = "posting_rule.view"
    }
}

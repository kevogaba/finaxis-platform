package com.finaxis.platform.accounting.application.rules

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.SnapshotIsolationGuard
import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.PostingRule
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRuleSelector
import com.finaxis.platform.accounting.domain.PostingRuleVersion
import com.finaxis.platform.accounting.domain.PostingRuleVersionStatus
import com.finaxis.platform.common.application.InvalidRequestException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.pagination.PaginationProperties
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The posting-rule reads ask the permission guard first and bound every page (#52). */
class PostingRuleQueryServiceTests {
    private val rules: PostingRuleStore = mock()
    private val permissions: AccountingPermissionGuard = mock()
    private val snapshots: SnapshotIsolationGuard = mock()
    private val service =
        PostingRuleQueryService(
            rules,
            permissions,
            PaginationProperties(25, 50),
            snapshots,
        )
    private val organisationId = uuidV7()
    private val actorId = uuidV7()

    @Test
    fun `a caller without the view is refused before any store is touched`() {
        doThrow(MissingPermissionException(AccountingPermissions.POSTING_RULE_VIEW))
            .whenever(permissions)
            .requireTenantPermission(
                actorId,
                organisationId,
                AccountingPermissions.POSTING_RULE_VIEW,
            )

        assertFailsWith<MissingPermissionException> {
            service.listRules(ListPostingRulesQuery(organisationId, actorId))
        }
        assertFailsWith<MissingPermissionException> {
            service.getRule(organisationId, uuidV7(), actorId)
        }
        assertFailsWith<MissingPermissionException> {
            service.listVersions(ListPostingRuleVersionsQuery(organisationId, actorId, uuidV7()))
        }
        verifyNoInteractions(rules)
    }

    @Test
    fun `the default page size applies, a rule page is cursored on its code and ends short`() {
        val rule = rule("R-2")
        doReturn(listOf(rule)).whenever(rules).listRules(organisationId, "E", "R-1", 25)

        val page =
            service.listRules(
                ListPostingRulesQuery(organisationId, actorId, eventCode = "E", afterCode = "R-1"),
            )

        assertEquals(25, page.pageSize)
        assertEquals(listOf(rule), page.items)
        assertNull(page.nextCursor, "a short page is the last")
    }

    @Test
    fun `a full rule page carries the last code as its cursor`() {
        val items = listOf(rule("R-1"), rule("R-2"))
        doReturn(items).whenever(rules).listRules(organisationId, null, null, 2)

        val page = service.listRules(ListPostingRulesQuery(organisationId, actorId, pageSize = 2))

        assertEquals("R-2", page.nextCursor)
    }

    @Test
    fun `a page size outside the bounds is an invalid_parameter 400 and nothing is read`() {
        listOf(
            ListPostingRulesQuery(organisationId, actorId, pageSize = 0),
            ListPostingRulesQuery(organisationId, actorId, pageSize = 51),
        ).forEach { query ->
            val failure = assertFailsWith<InvalidRequestException> { service.listRules(query) }
            assertEquals("invalid_parameter", failure.code)
        }
        verify(rules, never()).listRules(any(), anyOrNull(), anyOrNull(), any())
    }

    @Test
    fun `a rule or a rule's version list for an unknown rule is a 404, not an empty page`() {
        val ruleId = uuidV7()
        doReturn(null).whenever(rules).findRule(organisationId, ruleId)

        val failure =
            assertFailsWith<ResourceNotFoundException> {
                service.getRule(organisationId, ruleId, actorId)
            }
        assertEquals(PostingErrorCodes.POSTING_RULE_NOT_FOUND, failure.code)
        assertFailsWith<ResourceNotFoundException> {
            service.listVersions(ListPostingRuleVersionsQuery(organisationId, actorId, ruleId))
        }
        verify(rules, never()).listVersions(any(), any(), anyOrNull(), any())
    }

    @Test
    fun `a known rule's versions are paged newest first, the cursor is the lowest number`() {
        val rule = rule("R")
        doReturn(rule).whenever(rules).findRule(organisationId, rule.id)
        doReturn(listOf(version(rule.id, 4), version(rule.id, 3)))
            .whenever(rules)
            .listVersions(organisationId, rule.id, 5, 2)

        val page =
            service.listVersions(
                ListPostingRuleVersionsQuery(
                    organisationId,
                    actorId,
                    rule.id,
                    beforeVersionNumber = 5,
                    pageSize = 2,
                ),
            )

        assertEquals("3", page.nextCursor)
    }

    @Test
    fun `a version and its legs are read in one stable snapshot after the permission check`() {
        val version = version(uuidV7(), 1)
        doReturn(version).whenever(rules).findVersion(organisationId, version.id)
        doReturn(emptyList<PostingRuleLeg>()).whenever(rules).findLegs(organisationId, version.id)

        val detail = service.getVersionWithLegs(organisationId, version.id, actorId)

        assertEquals(version, detail.version)
        verify(snapshots).requireStableSnapshot(any(), any())
        doReturn(null).whenever(rules).findVersion(organisationId, version.id)
        assertFailsWith<ResourceNotFoundException> {
            service.getVersionWithLegs(organisationId, version.id, actorId)
        }
    }

    private fun rule(code: String) =
        PostingRule(uuidV7(), organisationId, code, "Rule", null, PostingRuleSelector("E"))

    private fun version(
        ruleId: UUID,
        number: Int,
    ) = PostingRuleVersion(
        id = uuidV7(),
        organisationId = organisationId,
        ruleId = ruleId,
        versionNumber = number,
        status = PostingRuleVersionStatus.DRAFT,
        effectiveFrom = LocalDate.of(2027, 1, 1),
        effectiveTo = null,
        description = null,
        rowVersion = 0,
    )
}

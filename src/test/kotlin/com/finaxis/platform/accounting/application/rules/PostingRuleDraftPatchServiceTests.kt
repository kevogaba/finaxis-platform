package com.finaxis.platform.accounting.application.rules

import com.finaxis.platform.accounting.AccountingPermissionGuard
import com.finaxis.platform.accounting.application.AccountingControls
import com.finaxis.platform.accounting.application.Patch
import com.finaxis.platform.accounting.domain.AccountResolution
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.PostingRule
import com.finaxis.platform.accounting.domain.PostingRuleLeg
import com.finaxis.platform.accounting.domain.PostingRuleSelector
import com.finaxis.platform.accounting.domain.PostingRuleVersion
import com.finaxis.platform.accounting.domain.PostingRuleVersionStatus
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A `PATCH` is checked, then locked, then read, then amended as a whole (#52). */
class PostingRuleDraftPatchServiceTests {
    private val rules: PostingRuleStore = mock()
    private val amendments: PostingRuleService = mock()
    private val permissions: AccountingPermissionGuard = mock()
    private val controls: AccountingControls = mock()
    private val service = PostingRuleDraftPatchService(rules, amendments, permissions, controls)
    private val organisationId = uuidV7()
    private val actorId = uuidV7()
    private val current =
        PostingRuleVersion(
            id = uuidV7(),
            organisationId = organisationId,
            ruleId = uuidV7(),
            versionNumber = 1,
            status = PostingRuleVersionStatus.DRAFT,
            effectiveFrom = LocalDate.of(2027, 1, 1),
            effectiveTo = null,
            description = "Stored",
            rowVersion = 3,
            createdBy = actorId,
        )
    private val storedLegs =
        listOf(
            PostingRuleLeg(
                1,
                PostingSide.DEBIT,
                LegAccount.Fixed(uuidV7()),
                "PRINCIPAL",
                BigDecimal(100),
                false,
                null,
            ),
        )

    @Test
    fun `a caller without update is refused before anything is read or locked`() {
        doThrow(MissingPermissionException(AccountingPermissions.POSTING_RULE_UPDATE))
            .whenever(permissions)
            .requireTenantPermission(
                actorId,
                organisationId,
                AccountingPermissions.POSTING_RULE_UPDATE,
            )

        assertFailsWith<MissingPermissionException> { service.patch(command()) }

        verifyNoInteractions(rules)
        verifyNoInteractions(amendments)
    }

    @Test
    fun `absent fields are carried over from the locked version and its stored legs`() {
        stubVersion()

        service.patch(command())

        val amend = argumentCaptor<AmendPostingRuleVersionCommand>()
        verify(amendments).amendDraft(amend.capture())
        with(amend.firstValue) {
            assertEquals(LocalDate.of(2027, 1, 1), effectiveFrom)
            assertEquals("Stored", description)
            assertEquals(storedLegs, legs)
            assertEquals(3L, expectedRowVersion)
        }
        inOrder(rules, amendments) {
            verify(rules).lockRule(organisationId, current.ruleId)
            verify(amendments).amendDraft(amend.firstValue)
        }
    }

    @Test
    fun `named fields replace the stored ones and an explicit null clears the description`() {
        stubVersion()
        val newLegs = storedLegs.map { it.copy(amountSource = "FEE") }

        service.patch(
            command(
                effectiveFrom = LocalDate.of(2027, 6, 1),
                legs = newLegs,
                description = Patch.Set(null),
            ),
        )

        val amend = argumentCaptor<AmendPostingRuleVersionCommand>()
        verify(amendments).amendDraft(amend.capture())
        assertEquals(LocalDate.of(2027, 6, 1), amend.firstValue.effectiveFrom)
        assertEquals(newLegs, amend.firstValue.legs)
        assertEquals(null, amend.firstValue.description)
    }

    @Test
    fun `an unknown version is a 404 and is not amended`() {
        doReturn(null).whenever(rules).findVersion(organisationId, current.id)

        assertFailsWith<ResourceNotFoundException> { service.patch(command()) }

        verifyNoInteractions(amendments)
    }

    private fun stubVersion() {
        doReturn(current).whenever(rules).findVersion(organisationId, current.id)
        doReturn(storedLegs).whenever(rules).findLegs(organisationId, current.id)
        val rule =
            PostingRule(current.ruleId, organisationId, "R", "Rule", null, PostingRuleSelector("E"))
        doReturn(rule).whenever(rules).lockRule(organisationId, current.ruleId)
    }

    private fun command(
        effectiveFrom: LocalDate? = null,
        legs: List<PostingRuleLeg>? = null,
        description: Patch<String?> = Patch.Unchanged,
    ) = PatchPostingRuleVersionCommand(
        organisationId = organisationId,
        actorId = actorId,
        versionId = current.id,
        expectedRowVersion = 3,
        effectiveFrom = effectiveFrom,
        legs = legs,
        description = description,
    )
}

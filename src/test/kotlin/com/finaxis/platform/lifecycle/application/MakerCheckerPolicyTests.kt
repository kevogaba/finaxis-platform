package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import org.mockito.Mockito.mock
import org.mockito.kotlin.whenever
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The maker-checker policy: required unless a tenant stored the literal `false`, except the
 * period-close switch, which is on only for a stored `true`.
 */
class MakerCheckerPolicyTests {
    private val settings = mock(OrganisationSettingsStore::class.java)
    private val organisations = mock(OrganisationLifecycleProvisioningStore::class.java)
    private val policy = MakerCheckerPolicy(settings, organisations)
    private val organisationId = uuidV7()

    private fun store(
        organisationId: UUID,
        key: String,
        value: String,
    ) {
        whenever(settings.currentSetting(organisationId, key))
            .thenReturn(StoredSetting(key, value, "BOOLEAN", false))
    }

    @Test
    fun `an unset setting means maker-checker is required`() {
        assertEquals(true, policy.requiredForUserInvites(organisationId))
        assertEquals(true, policy.requiredForBranchCreation(organisationId))
    }

    @Test
    fun `the catalogue default is on, so reading the default and the policy agree`() {
        listOf(
            TenantSettingCatalog.MAKER_CHECKER_USER_INVITES_KEY,
            TenantSettingCatalog.MAKER_CHECKER_BRANCH_CREATION_KEY,
        ).forEach { assertEquals("true", TenantSettingCatalog.require(it).defaultValue, it) }
    }

    @Test
    fun `only a stored false switches a control off, and each control on its own`() {
        store(organisationId, TenantSettingCatalog.MAKER_CHECKER_USER_INVITES_KEY, "false")

        assertEquals(false, policy.requiredForUserInvites(organisationId))
        assertEquals(true, policy.requiredForBranchCreation(organisationId))
    }

    @Test
    fun `a stored true or anything unrecognised keeps the control on`() {
        store(organisationId, TenantSettingCatalog.MAKER_CHECKER_USER_INVITES_KEY, "true")
        store(organisationId, TenantSettingCatalog.MAKER_CHECKER_BRANCH_CREATION_KEY, "no")

        assertEquals(true, policy.requiredForUserInvites(organisationId))
        assertEquals(true, policy.requiredForBranchCreation(organisationId))
    }

    @Test
    fun `the period-close switch is the other way round, on only for a stored true`() {
        // ADR 0048: it adds a control rather than relaxing one, so unset, the default and anything
        // unrecognised leave the direct close in place.
        val key = TenantSettingCatalog.MAKER_CHECKER_PERIOD_CLOSE_KEY
        assertEquals("false", TenantSettingCatalog.require(key).defaultValue)
        assertEquals(false, policy.requiredForPeriodClose(organisationId))
        listOf("false", "no", "TRUE ", "1").forEach { value ->
            store(organisationId, key, value)
            assertEquals(false, policy.requiredForPeriodClose(organisationId), value)
        }
        store(organisationId, key, "true")
        assertEquals(true, policy.requiredForPeriodClose(organisationId))
        assertEquals(true, key in TenantSettingCatalog.makerCheckerKeys, "audited HIGH, locked")
    }

    @Test
    fun `a share reversal takes a second person only for a stored true`() {
        // ADR 0064 S19, the owner's decision: a reversal is one step until the tenant says not.
        val key = TenantSettingCatalog.MAKER_CHECKER_SHARE_REVERSALS_KEY
        assertEquals("false", TenantSettingCatalog.require(key).defaultValue)
        assertEquals(false, policy.requiredForShareReversals(organisationId))
        listOf("false", "no", "TRUE ").forEach { value ->
            store(organisationId, key, value)
            assertEquals(false, policy.requiredForShareReversals(organisationId), value)
        }
        store(organisationId, key, "true")
        assertEquals(true, policy.requiredForShareReversals(organisationId))
        assertEquals(true, key in TenantSettingCatalog.makerCheckerKeys, "audited HIGH, locked")
    }

    @Test
    fun `a tenant switching a control off leaves another tenant's control on`() {
        val other = uuidV7()
        store(organisationId, TenantSettingCatalog.MAKER_CHECKER_BRANCH_CREATION_KEY, "false")

        assertEquals(false, policy.requiredForBranchCreation(organisationId))
        assertEquals(true, policy.requiredForBranchCreation(other))
    }

    @Test
    fun `a declared switch is required unless the stored value is the literal false`() {
        val switch = object : MakerCheckerSwitch("require_maker_checker_for_probe", "P", "P") {}
        assertEquals(true, policy.requiresSecondPerson(organisationId, switch))
        listOf("true", "FALSE", "no", "").forEach { value ->
            whenever(settings.sharedSettingValue(organisationId, switch.key)).thenReturn(value)
            assertEquals(true, policy.requiresSecondPerson(organisationId, switch), value)
        }
        whenever(settings.sharedSettingValue(organisationId, switch.key)).thenReturn("false")
        assertEquals(false, policy.requiresSecondPerson(organisationId, switch))
    }

    @Test
    fun `a switch key names its decision, and two settings cannot share one`() {
        assertFailsWith<IllegalArgumentException> {
            object : MakerCheckerSwitch("member_exit", "Exit", "Exit") {}
        }
        val one = object : MakerCheckerSwitch("require_maker_checker_for_probe", "P", "P") {}
        val two = object : MakerCheckerSwitch("require_maker_checker_for_probe", "Q", "Q") {}
        assertFailsWith<IllegalStateException> { TenantSettingDefinitions(listOf(one, two)) }
    }
}

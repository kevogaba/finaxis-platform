package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitches
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Whether a tenant keeps maker-checker segregation on a flow, read from its settings.
 *
 * Segregation is on unless the tenant has stored the literal `false`: an unset setting, and any
 * other value, count as required, so a tenant never loses a control by accident. The period-close
 * and share-reversal switches are the exceptions, on only for a stored `true`
 * ([requiredForPeriodClose], [requiredForShareReversals]). Turning one off
 * lifts only the segregation checks (who may approve); the approval step and its permission stay,
 * and an approval that relied on the lifted check is audited `HIGH`.
 */
@Component
class MakerCheckerPolicy(
    private val settings: OrganisationSettingsStore,
    private val organisations: OrganisationLifecycleProvisioningStore,
) : MakerCheckerSwitches {
    /**
     * A declared switch of ADR 0065. The organisation row is taken `FOR SHARE` first, which a
     * change of any switch takes `FOR NO KEY UPDATE`; the setting row is then read `FOR SHARE`, so
     * a `SERIALIZABLE` caller whose snapshot predates a committed turn-on fails and retries rather
     * than acting on the old `false`.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    override fun requiresSecondPerson(
        organisationId: UUID,
        switch: MakerCheckerSwitch,
    ): Boolean {
        organisations.lockOrganisationShared(organisationId)
        return settings.sharedSettingValue(organisationId, switch.key) != "false"
    }

    /** Whether a membership approval refuses the inviter and the invited user. */
    fun requiredForUserInvites(organisationId: UUID): Boolean =
        required(organisationId, TenantSettingCatalog.MAKER_CHECKER_USER_INVITES_KEY)

    /** Whether a branch approval refuses its maker and anyone who amended the branch. */
    fun requiredForBranchCreation(organisationId: UUID): Boolean =
        required(organisationId, TenantSettingCatalog.MAKER_CHECKER_BRANCH_CREATION_KEY)

    /**
     * Whether a fiscal-period close needs a second person (#379, ADR 0048): **on only while the
     * tenant stores the literal `true`**, the opposite of the two segregation switches above,
     * because this one adds a control rather than relaxing one. The caller reads it under the
     * organisation lock the setting's writer conflicts with.
     */
    fun requiredForPeriodClose(organisationId: UUID): Boolean =
        switchedOn(organisationId, TenantSettingCatalog.MAKER_CHECKER_PERIOD_CLOSE_KEY)

    /**
     * Whether the reversal of a share movement needs a second person (ADR 0064 S19): on only while
     * the tenant stores the literal `true`, as the owner decided.
     */
    fun requiredForShareReversals(organisationId: UUID): Boolean =
        switchedOn(organisationId, TenantSettingCatalog.MAKER_CHECKER_SHARE_REVERSALS_KEY)

    private fun switchedOn(
        organisationId: UUID,
        key: String,
    ): Boolean = settings.currentSetting(organisationId, key)?.value == "true"

    private fun required(
        organisationId: UUID,
        key: String,
    ): Boolean = settings.currentSetting(organisationId, key)?.value != "false"
}

package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Whether a tenant keeps maker-checker segregation on a flow, read from its settings.
 *
 * Segregation is on unless the tenant has stored the literal `false`: an unset setting, and any
 * other value, count as required, so a tenant never loses a control by accident. The period-close
 * switch is the exception, on only for a stored `true` ([requiredForPeriodClose]). Turning it off
 * lifts only the segregation checks (who may approve); the approval step and its permission stay,
 * and an approval that relied on the lifted check is audited `HIGH`.
 */
@Component
class MakerCheckerPolicy(
    private val settings: OrganisationSettingsStore,
) {
    /** Whether a membership approval refuses the inviter and the invited user. */
    fun requiredForUserInvites(organisationId: UUID): Boolean =
        required(organisationId, TenantSettingCatalog.MAKER_CHECKER_USER_INVITES_KEY)

    /** Whether a branch approval refuses its maker and anyone who amended the branch. */
    fun requiredForBranchCreation(organisationId: UUID): Boolean =
        required(organisationId, TenantSettingCatalog.MAKER_CHECKER_BRANCH_CREATION_KEY)

    /** Whether the approval of a share product's terms refuses their proposer (ADR 0064 S19). */
    fun requiredForShareProducts(organisationId: UUID): Boolean =
        required(organisationId, TenantSettingCatalog.MAKER_CHECKER_SHARE_PRODUCTS_KEY)

    /**
     * Whether a fiscal-period close needs a second person (#379, ADR 0048): **on only while the
     * tenant stores the literal `true`**, the opposite of the two segregation switches above,
     * because this one adds a control rather than relaxing one. The caller reads it under the
     * organisation lock the setting's writer conflicts with.
     */
    fun requiredForPeriodClose(organisationId: UUID): Boolean =
        settings
            .currentSetting(organisationId, TenantSettingCatalog.MAKER_CHECKER_PERIOD_CLOSE_KEY)
            ?.value == "true"

    private fun required(
        organisationId: UUID,
        key: String,
    ): Boolean = settings.currentSetting(organisationId, key)?.value != "false"
}

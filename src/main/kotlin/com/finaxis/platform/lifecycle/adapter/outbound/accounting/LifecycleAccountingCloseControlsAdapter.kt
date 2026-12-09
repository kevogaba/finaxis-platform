package com.finaxis.platform.lifecycle.adapter.outbound.accounting

import com.finaxis.platform.accounting.AccountingCloseControls
import com.finaxis.platform.lifecycle.application.MakerCheckerPolicy
import com.finaxis.platform.lifecycle.application.OrganisationLifecycleProvisioningStore
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Lifecycle implementation of the accounting close-control port (#379, ADR 0048 decision 2).
 *
 * Takes the organisation row `FOR SHARE` before it reads the setting. A change to a maker-checker
 * switch takes the same row `FOR NO KEY UPDATE` first (`TenantSettingsService`), which conflicts,
 * so the change waits for the close to commit, and a close that waited for a change reads the
 * committed value.
 */
@Component
class LifecycleAccountingCloseControlsAdapter(
    private val organisations: OrganisationLifecycleProvisioningStore,
    private val makerChecker: MakerCheckerPolicy,
) : AccountingCloseControls {
    override fun periodCloseRequiresSecondActor(organisationId: UUID): Boolean {
        organisations.lockOrganisationShared(organisationId)
        return makerChecker.requiredForPeriodClose(organisationId)
    }
}

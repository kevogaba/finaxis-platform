package com.finaxis.platform.lifecycle.adapter.outbound.shares

import com.finaxis.platform.lifecycle.application.MakerCheckerPolicy
import com.finaxis.platform.lifecycle.application.OrganisationLifecycleProvisioningStore
import com.finaxis.platform.shares.ShareReversalControls
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Reads the tenant's share-reversal switch (ADR 0064 S19) under the organisation row's shared
 * lock, which a change to any switch conflicts with (`TenantSettingsService`).
 */
@Component
class LifecycleShareReversalControlsAdapter(
    private val organisations: OrganisationLifecycleProvisioningStore,
    private val makerChecker: MakerCheckerPolicy,
) : ShareReversalControls {
    override fun requiresSecondPerson(organisationId: UUID): Boolean {
        organisations.lockOrganisationShared(organisationId)
        return makerChecker.requiredForShareReversals(organisationId)
    }
}

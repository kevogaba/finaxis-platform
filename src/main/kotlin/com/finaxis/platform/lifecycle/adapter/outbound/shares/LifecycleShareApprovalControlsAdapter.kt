package com.finaxis.platform.lifecycle.adapter.outbound.shares

import com.finaxis.platform.lifecycle.application.MakerCheckerPolicy
import com.finaxis.platform.lifecycle.application.OrganisationLifecycleProvisioningStore
import com.finaxis.platform.shares.ShareApprovalAct
import com.finaxis.platform.shares.ShareApprovalControls
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Reads the tenant's shares maker-checker switches (ADR 0064 S19) under the organisation row's
 * shared lock, which a change to any switch conflicts with (`TenantSettingsService`).
 */
@Component
class LifecycleShareApprovalControlsAdapter(
    private val organisations: OrganisationLifecycleProvisioningStore,
    private val makerChecker: MakerCheckerPolicy,
) : ShareApprovalControls {
    override fun requiresSecondPerson(
        organisationId: UUID,
        act: ShareApprovalAct,
    ): Boolean {
        organisations.lockOrganisationShared(organisationId)
        return when (act) {
            ShareApprovalAct.PRODUCT_TERMS -> makerChecker.requiredForShareProducts(organisationId)
        }
    }
}

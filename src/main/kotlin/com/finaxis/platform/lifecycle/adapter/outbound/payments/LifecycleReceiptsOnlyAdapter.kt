package com.finaxis.platform.lifecycle.adapter.outbound.payments

import com.finaxis.platform.common.payments.ReceiptsOnly
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Reads whether the tenant's payments come through receipts only (#583). A payment that began
 * before the switch commits as it began: what was taken directly until then stays as it is.
 */
@Component
class LifecycleReceiptsOnlyAdapter(
    private val settings: OrganisationSettingsStore,
) : ReceiptsOnly {
    override fun isOn(organisationId: UUID): Boolean {
        val key = TenantSettingCatalog.PAYMENTS_THROUGH_RECEIPTS_KEY
        return settings.currentSettings(organisationId, setOf(key))[key] == "true"
    }
}

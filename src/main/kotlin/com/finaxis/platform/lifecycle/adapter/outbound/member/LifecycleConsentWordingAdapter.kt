package com.finaxis.platform.lifecycle.adapter.outbound.member

import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.member.ConsentPurpose
import com.finaxis.platform.member.ConsentWordingLookup
import org.springframework.stereotype.Component
import java.util.UUID

/** Reads the consent wording versions a tenant stated in its settings. */
@Component
class LifecycleConsentWordingAdapter(
    private val settings: OrganisationSettingsStore,
) : ConsentWordingLookup {
    override fun currentWordings(organisationId: UUID): Map<ConsentPurpose, String> {
        val stored = settings.currentSettings(organisationId, KEYS.values.toSet())
        return KEYS.entries
            .mapNotNull { (purpose, key) -> stored[key]?.let { purpose to it } }
            .toMap()
    }

    private companion object {
        val KEYS =
            mapOf(
                ConsentPurpose.PROCESSING to TenantSettingCatalog.CONSENT_WORDING_PROCESSING_KEY,
                ConsentPurpose.MARKETING to TenantSettingCatalog.CONSENT_WORDING_MARKETING_KEY,
                ConsentPurpose.CREDIT_BUREAU to
                    TenantSettingCatalog.CONSENT_WORDING_CREDIT_BUREAU_KEY,
            )
    }
}

package com.finaxis.platform.lifecycle.adapter.outbound.member

import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.member.MemberFeeMappingLookup
import org.springframework.stereotype.Component
import java.util.UUID

/** Reads the mapping set a tenant's member fees post with from its settings. No default. */
@Component
class LifecycleMemberFeeMappingAdapter(
    private val settings: OrganisationSettingsStore,
) : MemberFeeMappingLookup {
    override fun entranceFeeMappingSetId(organisationId: UUID): UUID? {
        val key = TenantSettingCatalog.MEMBER_FEE_MAPPING_SET_KEY
        return settings.currentSettings(organisationId, setOf(key))[key]?.let(UUID::fromString)
    }
}

package com.finaxis.platform.lifecycle.adapter.outbound.member

import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.member.MemberRetentionLookup
import org.springframework.stereotype.Component
import java.util.UUID

/** Reads a tenant's retention period for former members from its settings. No default. */
@Component
class LifecycleMemberRetentionAdapter(
    private val settings: OrganisationSettingsStore,
) : MemberRetentionLookup {
    override fun exitedMemberRetentionYears(organisationId: UUID): Int? {
        val key = TenantSettingCatalog.MEMBER_RETENTION_YEARS_KEY
        return settings.currentSettings(organisationId, setOf(key))[key]?.toInt()
    }
}

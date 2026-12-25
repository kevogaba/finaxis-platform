package com.finaxis.platform.lifecycle.adapter.outbound.member

import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.member.MemberNoticeSettings
import org.springframework.stereotype.Component
import java.util.UUID

/** Reads a tenant's member notice switches from its settings; on unless stored `false`. */
@Component
class LifecycleMemberNoticeAdapter(
    private val settings: OrganisationSettingsStore,
) : MemberNoticeSettings {
    override fun noticesContactChange(organisationId: UUID): Boolean {
        val key = TenantSettingCatalog.MEMBER_CONTACT_CHANGE_NOTICE_KEY
        return settings.currentSettings(organisationId, setOf(key))[key] != "false"
    }
}

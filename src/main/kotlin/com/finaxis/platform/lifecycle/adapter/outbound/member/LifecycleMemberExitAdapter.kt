package com.finaxis.platform.lifecycle.adapter.outbound.member

import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.member.MemberExitSettings
import org.springframework.stereotype.Component
import java.util.UUID

/** Reads a tenant's exit settings; the signed request is not required unless stored `true`. */
@Component
class LifecycleMemberExitAdapter(
    private val settings: OrganisationSettingsStore,
) : MemberExitSettings {
    override fun requiresSignedRequest(organisationId: UUID): Boolean {
        val key = TenantSettingCatalog.MEMBER_EXIT_SIGNED_REQUEST_KEY
        return settings.currentSettings(organisationId, setOf(key))[key] == "true"
    }
}

package com.finaxis.platform.lifecycle.application.makerchecker

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.TenantCaller
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.lifecycle.application.TenantSettingDefinitions
import com.finaxis.platform.lifecycle.domain.MakerCheckerSwitchPermissions
import com.finaxis.platform.lifecycle.domain.TenantSettingDefinition
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** Whether the decision behind one setting needs a second person now. */
data class MakerCheckerSwitchState(
    val settingKey: String,
    val secondPersonRequired: Boolean,
)

/**
 * Which decisions of a tenant need a second person (ADR 0066). An officer who made a request has
 * to know it before they act, and need not hold `settings.view`: it is the tenant's rule for its
 * own staff, so every active member may read it. An act still reads its own switch under the lock.
 */
@Service
class MakerCheckerSwitchQueryService(
    private val permissionGuard: PermissionGuard,
    private val definitions: TenantSettingDefinitions,
    private val settings: OrganisationSettingsStore,
) {
    /** Every switch of the caller's tenant by key, stored or not. */
    @GatedRead
    @Transactional(readOnly = true)
    fun states(caller: TenantCaller): List<MakerCheckerSwitchState> {
        permissionGuard.requirePermission(
            caller.actorId,
            caller.activeOrganisationId,
            MakerCheckerSwitchPermissions.READ_STATES,
        )
        val switches =
            definitions.all.filter { definitions.isMakerCheckerSwitch(it.key) }
        val stored =
            settings.currentSettings(
                caller.activeOrganisationId,
                switches.map(TenantSettingDefinition::key).toSet(),
            )
        return switches
            .map { MakerCheckerSwitchState(it.key, it.isOn(stored[it.key])) }
            .sortedBy { it.settingKey }
    }
}

package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.audit.ColumnChange
import com.finaxis.platform.common.audit.ConfigurationChange
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.lifecycle.domain.TenantSettingValueType
import java.util.UUID

/**
 * The platform's marker setting that `OrganisationSetupRequirement.DEFAULT_SETTINGS` looks for. It
 * is not a tenant setting and not in `TenantSettingCatalog`: the platform writes it at approval, so
 * it is constructed here already typed.
 */
internal val PLATFORM_DEFAULT_SETTINGS: List<StoredSetting> =
    listOf(
        StoredSetting(
            key = "settings.operational",
            value = "true",
            valueType = TenantSettingValueType.STRING.name,
            sensitive = false,
        ),
    )

/**
 * Writes [settings] for [organisationId] as [actorId], then records one configuration change per
 * setting, in the caller's transaction (regulatory follow-up 2; #504, ADR 0060 D9). Each setting is
 * new to the tenant, so each change is an `ADD` with no prior side, and a sensitive setting is
 * masked by the same [ColumnChange] path a settings edit takes. The rows commit or roll back with
 * the setting rows they describe; with no settings, no row is written.
 *
 * @param approvedBy the checker who approved the write, or `null` when no approval act made it
 */
internal fun OrganisationLifecycleProvisioningStore.saveAndRecordSettings(
    recorder: ConfigurationChangeRecorder,
    organisationId: UUID,
    settings: List<StoredSetting>,
    actorId: UUID,
    approvedBy: UUID? = null,
) {
    saveSettings(organisationId, settings, actorId)
    settings.forEach { setting ->
        recorder.record(
            ConfigurationChange(
                organisationId = organisationId,
                actorId = actorId,
                module = CONFIGURATION_MODULE,
                entityType = TENANT_SETTING_ENTITY,
                entityId = organisationId,
                tableAffected = SETTING_TABLE,
                columns = listOf(ColumnChange.added(setting.key, setting.value, setting.sensitive)),
                approvedBy = approvedBy,
            ),
        )
    }
}

/**
 * Writes the platform's defaults for an approved tenant as the system ([systemActor]), approved by
 * the approving checker named in [command] (see [saveAndRecordSettings]).
 */
internal fun OrganisationLifecycleProvisioningStore.saveAndRecordPlatformDefaults(
    recorder: ConfigurationChangeRecorder,
    command: ApproveOrganisationProvisioningCommand,
    systemActor: UUID,
) {
    saveAndRecordSettings(
        recorder,
        command.organisationId,
        PLATFORM_DEFAULT_SETTINGS,
        systemActor,
        approvedBy = command.actorId,
    )
}

// The names TenantSettingsService records its edits under, so a tenant's log reads as one.
private const val CONFIGURATION_MODULE = "lifecycle"
private const val TENANT_SETTING_ENTITY = "TENANT_SETTING"
private const val SETTING_TABLE = "organisation_setting"

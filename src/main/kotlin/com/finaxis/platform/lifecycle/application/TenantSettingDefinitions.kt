package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.makerchecker.MakerCheckerSwitch
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.lifecycle.domain.TenantSettingDefinition
import com.finaxis.platform.lifecycle.domain.TenantSettingValueType
import org.springframework.stereotype.Component

/**
 * Every tenant setting: the [TenantSettingCatalog] and one `BOOLEAN` setting, default `true`, for
 * each [MakerCheckerSwitch] bean a flow declares (ADR 0065). Two settings of one key stop the
 * start-up.
 */
@Component
class TenantSettingDefinitions(
    switches: List<MakerCheckerSwitch>,
) {
    /** The catalogue's settings, then the declared switches by key. */
    val all: List<TenantSettingDefinition> =
        TenantSettingCatalog.definitions + switches.sortedBy { it.key }.map(::definitionOf)

    private val byKey = all.associateBy(TenantSettingDefinition::key)

    init {
        check(byKey.size == all.size) {
            "Two tenant settings share a key: " +
                all.groupBy { it.key }.filterValues { it.size > 1 }.keys
        }
    }

    /** The definition for [key], or null when no setting has it. */
    fun definition(key: String): TenantSettingDefinition? = byKey[key]

    /** The definition for [key]; throws [InvalidOperationException] when unknown. */
    fun require(key: String): TenantSettingDefinition =
        byKey[key]
            ?: throw InvalidOperationException(safeDetail = "Unknown tenant setting key: $key")

    /**
     * Whether [key] switches a maker-checker control, the older three included: a change is
     * audited `HIGH` and serialised with the approvals that read it.
     */
    fun isMakerCheckerSwitch(key: String): Boolean =
        key in TenantSettingCatalog.makerCheckerKeys || byKey[key]?.guardedSwitch == true

    private fun definitionOf(switch: MakerCheckerSwitch) =
        TenantSettingDefinition(
            key = switch.key,
            valueType = TenantSettingValueType.BOOLEAN,
            sensitive = false,
            platformAdminOnly = false,
            defaultValue = "true",
            label = switch.label,
            description = switch.description,
            group = APPROVALS_GROUP,
            guardedSwitch = true,
        )

    private companion object {
        const val APPROVALS_GROUP = "Approvals"
    }
}

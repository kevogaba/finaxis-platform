package com.finaxis.platform.lifecycle.adapter.outbound.member

import com.finaxis.platform.lifecycle.application.BranchLifecycleStore
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.member.MemberNumberFormat
import com.finaxis.platform.member.MemberNumberFormatLookup
import org.springframework.stereotype.Component
import java.util.UUID

/** Reads a tenant's member-number format from its settings and, if included, the branch code. */
@Component
class LifecycleMemberNumberFormatAdapter(
    private val settings: OrganisationSettingsStore,
    private val branches: BranchLifecycleStore,
) : MemberNumberFormatLookup {
    override fun formatFor(
        organisationId: UUID,
        homeBranchId: UUID,
    ): MemberNumberFormat {
        val stored =
            settings.currentSettings(
                organisationId,
                setOf(
                    TenantSettingCatalog.MEMBER_NUMBER_PREFIX_KEY,
                    TenantSettingCatalog.MEMBER_NUMBER_PADDING_KEY,
                    TenantSettingCatalog.MEMBER_NUMBER_BRANCH_CODE_KEY,
                ),
            )

        fun value(key: String): String? =
            stored[key] ?: TenantSettingCatalog.require(key).defaultValue

        val includesBranch =
            value(TenantSettingCatalog.MEMBER_NUMBER_BRANCH_CODE_KEY).toBoolean()
        return MemberNumberFormat(
            prefix = value(TenantSettingCatalog.MEMBER_NUMBER_PREFIX_KEY),
            branchCode =
                if (includesBranch) {
                    checkNotNull(branches.branchCode(organisationId, homeBranchId)) {
                        "The home branch of a member number does not exist."
                    }
                } else {
                    null
                },
            padding =
                checkNotNull(value(TenantSettingCatalog.MEMBER_NUMBER_PADDING_KEY)).toInt(),
        )
    }
}

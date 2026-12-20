package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.lifecycle.domain.TenantSettingDefinition
import com.finaxis.platform.lifecycle.domain.TenantSettingValueType
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

/**
 * A draft refuses a sensitive setting before any write (#505): its value would need the tenant's
 * data key, which only approval creates (ADR 0060 W6). No catalogue key is sensitive today, so the
 * refusal is proven on a definition built for the test.
 */
class StoredSettingDraftTests {
    @Test
    fun `a draft refuses a sensitive setting with a clean invalid-operation refusal`() {
        val sensitive =
            TenantSettingDefinition(
                key = "test_secret",
                valueType = TenantSettingValueType.STRING,
                sensitive = true,
                platformAdminOnly = false,
                defaultValue = null,
                label = "Secret",
                description = "A sensitive test setting.",
                group = "test",
            )

        assertFailsWith<InvalidOperationException> {
            StoredSetting.requireNotSensitive(sensitive)
        }
    }

    @Test
    fun `a draft accepts a setting that is not sensitive`() {
        val plain =
            TenantSettingDefinition(
                key = "test_plain",
                valueType = TenantSettingValueType.STRING,
                sensitive = false,
                platformAdminOnly = false,
                defaultValue = null,
                label = "Plain",
                description = "A plain test setting.",
                group = "test",
            )

        StoredSetting.requireNotSensitive(plain)
        val draft =
            StoredSetting.fromCatalog(
                TenantSettingCatalog.BUSINESS_DATE_AUTO_ADVANCE_KEY,
                "false",
            )
        assertFalse(draft.sensitive)
    }
}

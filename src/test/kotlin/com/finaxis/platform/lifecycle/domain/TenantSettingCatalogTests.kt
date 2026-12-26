package com.finaxis.platform.lifecycle.domain

import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.common.application.InvalidOperationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TenantSettingCatalogTests {
    @Test
    fun `catalog exposes its settings`() {
        assertEquals(
            setOf(
                "default_timezone",
                "base_currency",
                "require_maker_checker_for_user_invites",
                "require_maker_checker_for_branch_creation",
                "require_maker_checker_for_period_close",
                "business_date_auto_advance_enabled",
                "audit_retention_days",
                "member_number_prefix",
                "member_number_padding",
                "member_number_includes_branch_code",
                "member_exit_signed_request_required",
                "member_exited_retention_years",
                "member_contact_change_notice_enabled",
                "member_fee_mapping_set_id",
                "member_consent_wording_processing",
                "member_consent_wording_marketing",
                "member_consent_wording_credit_bureau",
                "payments_mapping_set_id",
                "cash_denominations",
                "payments_through_receipts",
            ),
            TenantSettingCatalog.keys(),
        )
    }

    @Test
    fun `the three older switches are guarded, each with its own polarity`() {
        val invites = TenantSettingCatalog.require("require_maker_checker_for_user_invites")
        val branches = TenantSettingCatalog.require("require_maker_checker_for_branch_creation")
        val periodClose = TenantSettingCatalog.require("require_maker_checker_for_period_close")

        listOf(invites, branches, periodClose).forEach { assertTrue(it.guardedSwitch, it.key) }
        listOf(invites, branches).forEach {
            assertTrue(it.isOn(null))
            assertTrue(it.isOn("true"))
            assertFalse(it.isOn("false"))
        }
        assertFalse(periodClose.isOn(null))
        assertFalse(periodClose.isOn("false"))
        assertTrue(periodClose.isOn("true"))
    }

    @Test
    fun `the entrance fee mapping set is a uuid`() {
        val key = "member_fee_mapping_set_id"
        val id = "01935b4e-9c1a-7c3e-8f00-0123456789ab"
        assertEquals(id, TenantSettingCatalog.canonicalize(key, " $id "))
        listOf("MAIN", "01935b4e", "$id,$id").forEach {
            assertFailsWith<InvalidOperationException>(it) {
                TenantSettingCatalog.canonicalize(key, it)
            }
        }
    }

    @Test
    fun `a member number prefix holds up to six capitals, digits, slashes and hyphens`() {
        val key = "member_number_prefix"
        listOf("M", "SAC/26", "A-1", "123456").forEach {
            assertEquals(it, TenantSettingCatalog.canonicalize(key, " $it "))
        }
        listOf("m", "SACCO12", "A B", "A_1", "Á").forEach {
            assertFailsWith<InvalidOperationException>(it) {
                TenantSettingCatalog.canonicalize(key, it)
            }
        }
    }

    @Test
    fun `member number padding runs from one to twelve`() {
        val key = "member_number_padding"
        assertEquals("1", TenantSettingCatalog.canonicalize(key, "1"))
        assertEquals("12", TenantSettingCatalog.canonicalize(key, "12"))
        listOf("0", "13", "six").forEach {
            assertFailsWith<InvalidOperationException>(it) {
                TenantSettingCatalog.canonicalize(key, it)
            }
        }
    }

    @Test
    fun `audit_retention_days is platform-admin-only`() {
        assertTrue(TenantSettingCatalog.require("audit_retention_days").platformAdminOnly)
        assertFalse(TenantSettingCatalog.require("base_currency").platformAdminOnly)
    }

    @Test
    fun `require rejects an unknown key`() {
        assertFailsWith<InvalidOperationException> { TenantSettingCatalog.require("nope") }
    }

    @Test
    fun `canonicalize accepts a valid IANA timezone`() {
        assertEquals(
            "Africa/Nairobi",
            TenantSettingCatalog.canonicalize("default_timezone", "Africa/Nairobi"),
        )
    }

    @Test
    fun `canonicalize rejects a non-IANA timezone`() {
        assertFailsWith<InvalidOperationException> {
            TenantSettingCatalog.canonicalize("default_timezone", "EST")
        }
    }

    @Test
    fun `canonicalize normalizes and validates an ISO 4217 currency`() {
        assertEquals("KES", TenantSettingCatalog.canonicalize("base_currency", "kes"))
    }

    @Test
    fun `canonicalize rejects an unknown currency`() {
        listOf("XXY", "ZZZ").forEach { code ->
            val failure =
                assertFailsWith<InvalidOperationException> {
                    TenantSettingCatalog.canonicalize("base_currency", code)
                }
            // Accounting's code, not the catalog's generic invalid_operation: the same string is
            // refused with the same code here, at provisioning, and at a posting.
            assertEquals(MoneyPolicy.CURRENCY_INVALID, failure.code)
        }
    }

    @Test
    fun `canonicalize rejects a currency with no minor unit`() {
        // XXX and the metals are known to the JDK but have defaultFractionDigits -1, so no amount
        // can be settled in them. Accepting one would leave a tenant unable to post in either
        // direction, which is the failure this check exists to prevent.
        listOf("XXX", "XAU", "xau").forEach { code ->
            val failure =
                assertFailsWith<InvalidOperationException> {
                    TenantSettingCatalog.canonicalize("base_currency", code)
                }
            assertEquals(MoneyPolicy.CURRENCY_INVALID, failure.code)
        }
    }

    @Test
    fun `canonicalize accepts real settlement currencies`() {
        assertEquals("USD", TenantSettingCatalog.canonicalize("base_currency", " usd "))
        assertEquals("JPY", TenantSettingCatalog.canonicalize("base_currency", "JPY"))
    }

    @Test
    fun `canonicalize validates boolean and integer settings`() {
        assertEquals(
            "true",
            TenantSettingCatalog.canonicalize("business_date_auto_advance_enabled", "TRUE"),
        )
        assertEquals("2555", TenantSettingCatalog.canonicalize("audit_retention_days", "2555"))
        // Below the seven-year floor, zero included, or past a century, is refused (#278).
        listOf("0", "30", "2554", "36501").forEach { days ->
            assertFailsWith<InvalidOperationException>(days) {
                TenantSettingCatalog.canonicalize("audit_retention_days", days)
            }
        }
        assertFailsWith<InvalidOperationException> {
            TenantSettingCatalog.canonicalize("business_date_auto_advance_enabled", "yes")
        }
        assertFailsWith<InvalidOperationException> {
            TenantSettingCatalog.canonicalize("audit_retention_days", "-1")
        }
    }
}

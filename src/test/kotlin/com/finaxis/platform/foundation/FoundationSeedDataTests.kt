package com.finaxis.platform.foundation

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.domain.MoneyPolicy
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.iam.adapter.inbound.startup.BootstrapIdentityStartupCheck
import com.finaxis.platform.iam.config.BootstrapIdentityCheckProperties
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class FoundationSeedDataTests(
    private val jdbcTemplate: JdbcTemplate,
    private val applicationContext: ApplicationContext,
) {
    /**
     * The bootstrap identity check (#477) is registered in the full application and is `OFF`
     * outside production, so this context starts without reading its memberships.
     */
    @Test
    fun `the bootstrap identity check is registered and OFF outside production`() {
        assertNotNull(applicationContext.getBean(BootstrapIdentityStartupCheck::class.java))
        assertEquals(
            BootstrapIdentityCheckProperties.Mode.OFF,
            applicationContext
                .getBean(BootstrapIdentityCheckProperties::class.java)
                .bootstrapIdentityCheck,
        )
    }

    /**
     * The data check that stands in for an ISO 4217 `CHECK` constraint, which SQL cannot express.
     *
     * ADR 0019 rules a currency reference table out on purpose - "a second source of truth for
     * currency codes is a bug factory, and a table would have to be maintained against a standard
     * that already ships with the JDK" - so there is nothing for a constraint to reference, and
     * the JDK's set drifts between releases anyway. The boundaries that *supply* the value
     * validate it (provisioning and the `base_currency` setting, both through [MoneyPolicy]);
     * this covers the rows `V1`-`V3` wrote before those boundaries existed, and it is the one
     * check that also fails the day a JDK upgrade withdraws a code a seeded tenant is denominated
     * in - which a constraint written today could never notice.
     */
    @Test
    fun `every migration-seeded base currency is a code java util Currency knows`() {
        val seeded = seededBaseCurrencies()

        assertEquals(setOf("PLATFORM", "FINAXIS-LOCAL"), seeded.keys)
        seeded.forEach { (tenantCode, currencyCode) ->
            assertEquals(
                currencyCode,
                MoneyPolicy.requireCurrency(currencyCode).currencyCode,
                "$tenantCode is denominated in a code the JDK does not know",
            )
        }
    }

    @Test
    fun `every seeded organisation that can post is denominated in a settlement currency`() {
        val seeded = seededBaseCurrencies()

        // PLATFORM is the one deliberate exception, and XXX is deliberately what ISO 4217 means by
        // it: "no currency". It is written by V2 rather than provisioned, so it never passes the
        // boundary that enforces this rule; and it is a scope holder rather than a ledger, which is
        // what the two assertions below check. Requiring a minor unit of it would demand a
        // denomination for an organisation that can never hold an amount.
        //
        // Note the exemption is NOT that it owns no branch - journal_entry.branch_id is nullable,
        // so a posting does not need one. What actually stops it is that it has no chart of
        // accounts to name legs against and no fiscal period to post into.
        assertEquals("XXX", seeded.getValue("PLATFORM"))
        assertFailsWith<InvalidOperationException> {
            MoneyPolicy.requireSettlementCurrency(seeded.getValue("PLATFORM"))
        }
        assertEquals(
            0L,
            jdbcTemplate.queryForObject(
                """
                SELECT (SELECT COUNT(*) FROM gl_account
                        WHERE organisation_id = '00000000-0000-0000-0000-000000000000')
                     + (SELECT COUNT(*) FROM accounting_fiscal_period
                        WHERE organisation_id = '00000000-0000-0000-0000-000000000000')
                """.trimIndent(),
                Long::class.java,
            ),
            "PLATFORM is exempt only because it has no chart of accounts and no fiscal period, " +
                "so no posting can resolve legs or a period for it",
        )

        (seeded - "PLATFORM").forEach { (tenantCode, currencyCode) ->
            assertEquals(
                currencyCode,
                MoneyPolicy.requireSettlementCurrency(currencyCode).currencyCode,
                "$tenantCode could be activated and then never post in $currencyCode",
            )
        }
    }

    private fun seededBaseCurrencies(): Map<String, String> =
        jdbcTemplate
            .queryForList(
                """
                SELECT tenant_code, base_currency_code
                FROM organisation
                WHERE tenant_code IN ('PLATFORM', 'FINAXIS-LOCAL')
                """.trimIndent(),
            ).associate { row ->
                (row["tenant_code"] as String) to (row["base_currency_code"] as String).trim()
            }

    @Test
    fun `platform reference data contains the exact permission catalogue`() {
        val actual =
            jdbcTemplate
                .queryForList("SELECT permission_code FROM permission", String::class.java)
                .filterNotNull()

        // Sorting happens in Kotlin, not SQL: PostgreSQL's default collation ignores punctuation,
        // so `ORDER BY permission_code` interleaves `branch_assignment.view` with the `branch.*`
        // codes differently from Kotlin's natural ordering. The catalogue's content is what
        // matters here, not the database's collation.
        assertEquals(expectedPermissionCodes.sorted(), actual.sorted())
    }

    @Test
    fun `permission catalogue has no duplicate codes and drops the legacy logistics permission`() {
        val codes =
            jdbcTemplate
                .queryForList("SELECT permission_code FROM permission", String::class.java)
                .filterNotNull()

        assertEquals(codes.size, codes.toSet().size, "permission_code must be unique")
        assertEquals(EXPECTED_CATALOGUE_SIZE, codes.size)
        assertTrue(
            "logistics.shipment.approve" !in codes,
            "the logistics leftover must not survive the greenfield reset",
        )
    }

    @Test
    fun `platform super admin holds the entire permission catalogue`() {
        val missing =
            jdbcTemplate.queryForList(
                """
                SELECT p.permission_code
                FROM permission p
                WHERE NOT EXISTS (
                    SELECT 1 FROM role_permission rp
                    WHERE rp.permission_id = p.id
                      AND rp.role_id = '50000000-0000-0000-0000-000000000001'
                )
                ORDER BY p.permission_code
                """.trimIndent(),
                String::class.java,
            )
        assertEquals(emptyList(), missing)
    }

    @Test
    fun `platform support holds its operational reads and what it needs to enter the platform`() {
        val actual = codesHeldBy("50000000-0000-0000-0000-000000000002")
        // V2 gave it two reads it could never exercise, because nothing let it select the PLATFORM
        // organisation. V23 adds the selection, the profile read and the platform reads.
        assertEquals(PLATFORM_SUPPORT_PERMISSION_CODES.sorted(), actual.sorted())
    }

    @Test
    fun `platform super admin holds every active code`() {
        assertEquals(
            emptyList(),
            jdbcTemplate.queryForList(
                """
                SELECT p.permission_code FROM permission p
                WHERE p.status = 'ACTIVE' AND NOT EXISTS (
                    SELECT 1 FROM role_permission rp
                    WHERE rp.permission_id = p.id
                      AND rp.role_id = '50000000-0000-0000-0000-000000000001'
                )
                ORDER BY p.permission_code
                """.trimIndent(),
                String::class.java,
            ),
        )
    }

    @Test
    fun `bootstrap administrator satisfies every login pre-check`() {
        val row =
            jdbcTemplate.queryForMap(
                """
                SELECT o.status AS org_status,
                       u.status AS user_status,
                       m.membership_status,
                       (SELECT COUNT(*) FROM user_branch_assignment a
                         WHERE a.user_id = u.id AND a.status = 'ACTIVE') AS branch_count,
                       (SELECT COUNT(*) FROM user_role_assignment r
                         WHERE r.user_id = u.id AND r.status = 'ACTIVE') AS role_count,
                       (SELECT COUNT(*) FROM keycloak_identity_link k
                         WHERE k.user_id = u.id AND k.unlinked_at IS NULL) AS identity_count,
                       (SELECT COUNT(*) FROM role_permission rp
                         WHERE rp.role_id = '77777777-7777-7777-7777-777777777777') AS perm_count
                FROM user_account u
                JOIN user_organisation_membership m ON m.user_id = u.id
                JOIN organisation o ON o.id = m.organisation_id
                WHERE u.id = '11111111-1111-1111-1111-111111111111'
                  AND o.id = '22222222-2222-2222-2222-222222222222'
                """.trimIndent(),
            )

        assertEquals("ACTIVE", row["org_status"])
        assertEquals("ACTIVE", row["user_status"])
        assertEquals("ACTIVE", row["membership_status"])
        assertTrue((row["branch_count"] as Long) >= 1)
        assertTrue((row["role_count"] as Long) >= 1)
        assertEquals(1L, row["identity_count"])
        assertTrue((row["perm_count"] as Long) > 0)
    }

    @Test
    fun `bootstrap administrator holds every active tenant-scope permission`() {
        val held = codesHeldBy(LOCAL_ADMIN_ROLE_ID)
        val tenantScope =
            jdbcTemplate
                .queryForList(
                    "SELECT permission_code FROM permission " +
                        "WHERE grant_scope = 'TENANT' AND status = 'ACTIVE'",
                    String::class.java,
                ).filterNotNull()

        // V3 and V4 gave it 33 codes, V23 all of its scope: it is the tenant administrator
        // local.admin and local.checker actually log in with, and audit.view was never among them.
        assertEquals(tenantScope.sorted(), held.sorted())
        assertTrue(listOf("user.invite", "user.approve", "audit.view").all { it in held })
        assertTrue("tenant.create" !in held, "a platform-only code is inert in a tenant")
    }

    private fun codesHeldBy(roleId: String): List<String> =
        jdbcTemplate
            .queryForList(
                """
                SELECT p.permission_code
                FROM role_permission rp
                JOIN permission p ON p.id = rp.permission_id AND p.status = 'ACTIVE'
                WHERE rp.role_id = '$roleId'
                """.trimIndent(),
                String::class.java,
            ).filterNotNull()

    @Test
    fun `a distinct bootstrap checker exists to approve the administrator's first invitation`() {
        val row =
            jdbcTemplate.queryForMap(
                """
                SELECT u.status AS user_status,
                       m.membership_status,
                       r.status AS role_status,
                       r.role_id,
                       (SELECT COUNT(*) FROM keycloak_identity_link k
                         WHERE k.user_id = u.id AND k.unlinked_at IS NULL) AS identity_count
                FROM user_account u
                JOIN user_organisation_membership m ON m.user_id = u.id
                JOIN user_role_assignment r ON r.user_id = u.id AND r.status = 'ACTIVE'
                  AND r.organisation_id = '$BOOTSTRAP_ORGANISATION_ID'
                WHERE u.id = '$CHECKER_USER_ID'
                  AND m.organisation_id = '$BOOTSTRAP_ORGANISATION_ID'
                """.trimIndent(),
            )

        assertEquals("ACTIVE", row["user_status"])
        assertEquals("ACTIVE", row["membership_status"])
        assertEquals("ACTIVE", row["role_status"])
        assertEquals(LOCAL_ADMIN_ROLE_ID, row["role_id"].toString())
        assertEquals(1L, row["identity_count"])
        assertNotEquals(BOOTSTRAP_ADMINISTRATOR_ID, CHECKER_USER_ID)
    }

    private companion object {
        const val BOOTSTRAP_ORGANISATION_ID = "22222222-2222-2222-2222-222222222222"
        const val BOOTSTRAP_ADMINISTRATOR_ID = "11111111-1111-1111-1111-111111111111"
        const val LOCAL_ADMIN_ROLE_ID = "77777777-7777-7777-7777-777777777777"
        const val CHECKER_USER_ID = "dddddddd-dddd-dddd-dddd-dddddddddd01"
        const val EXPECTED_CATALOGUE_SIZE = 244

        val PLATFORM_SUPPORT_PERMISSION_CODES =
            listOf(
                "audit.view",
                "auth.select_organisation",
                "branch.view",
                "branch_assignment.view",
                "business_date.view",
                "iam.profile.read",
                "membership.view",
                "permission.view",
                "role.view",
                "role_assignment.view",
                "tenant.view",
                "user.view",
            )

        val expectedPermissionCodes =
            listOf(
                "background_job.rerun",
                "background_job.view",
                "account_mapping.approve",
                "account_mapping.propose",
                "account_mapping.view",
                "accounting_draft.cancel",
                "accounting_report.export",
                "accounting_report.view",
                "audit.export",
                "audit.view",
                "auth.select_branch",
                "auth.select_organisation",
                "authority_limit.approve",
                "authority_limit.propose",
                "authority_limit.view",
                "branch.activate",
                "balance_watch_threshold.approve",
                "balance_watch_threshold.propose",
                "branch.approve",
                "branch.close",
                "branch.create",
                "branch.reactivate",
                "branch.suspend",
                "branch.update",
                "branch.view",
                "branch_assignment.view",
                "business_calendar.approve",
                "business_calendar.propose",
                "business_calendar.view",
                "bylaw.approve",
                "bylaw.propose",
                "bylaw.view",
                "data_subject_request.approve",
                "data_subject_request.manage",
                "data_subject_request.view",
                "member_consent.record",
                "employer.approve",
                "employer.manage",
                "employer.view",
                "business_date.advance",
                "business_date.reopen",
                "business_date.view",
                "cob.complete",
                "cob.start",
                "config_change.view",
                "exchange_rate.approve",
                "exchange_rate.propose",
                "exchange_rate.view",
                "exchange_rate_tolerance.approve",
                "exchange_rate_tolerance.propose",
                "fiscal_period.close",
                "fiscal_period.lock",
                "fiscal_period.open",
                "fiscal_period.reopen",
                "fiscal_period.view",
                "fx_revaluation.run",
                "fx_revaluation.view",
                "gl_account.approve",
                "gl_account.create",
                "gl_account.deactivate",
                "gl_account.submit",
                "gl_account.update",
                "gl_account.view",
                "iam.profile.read",
                "journal.approve",
                "journal.create_manual",
                "journal.post_inter_branch",
                "journal.post_prior_period",
                "journal.reverse",
                "journal.submit",
                "journal.view",
                "maker_checker_switch.disable",
                "market_holiday.manage",
                "notification_default_template.manage",
                "member.approve",
                "member.capture",
                "member.view",
                "member_identity.verify",
                "member_document.view",
                "member_change.approve",
                "member_status.change",
                "member_status.approve",
                "member.import",
                "member.import_approve",
                "member_exit.approve",
                "membership.reactivate",
                "membership.revoke",
                "membership.suspend",
                "membership.update",
                "membership.view",
                "chart_template.adopt",
                "chart_template.approve",
                "appropriation.approve",
                "appropriation.prepare",
                "appropriation.view",
                "notification_template.manage",
                "notification_template.view",
                "opening_balance.approve",
                "opening_balance.prepare",
                "opening_balance.reverse",
                "opening_balance.view",
                "permission.view",
                "posting_rule.approve",
                "posting_rule.create",
                "posting_rule.submit",
                "posting_rule.update",
                "posting_rule.view",
                "reconciliation.resolve",
                "reconciliation.run",
                "reconciliation.view",
                "regulatory_binding.approve",
                "regulatory_binding.request",
                "regulatory_pack.approve",
                "regulatory_pack.propose",
                "regulatory_pack.view",
                "regulatory_policy.view",
                "role.activate",
                "role.archive",
                "role.assign_permission",
                "role.create",
                "role.deactivate",
                "role.remove_permission",
                "role.update",
                "role.view",
                "role_assignment.view",
                "settings.update",
                "settings.view",
                "till.view",
                "till.manage",
                "till_session.operate",
                "till_session.supervise",
                "cash_transfer.request",
                "cash_transfer.approve",
                "statement.view",
                "statement.import",
                "payout.view",
                "payout.prepare",
                "payout.approve",
                "member_payout_account.propose",
                "member_payout_account.approve",
                "checkoff.view",
                "checkoff.prepare",
                "checkoff.approve",
                "day_end.carry_forward",
                "business_date.override",
                "receipt.view",
                "receipt.record",
                "receipt.request_reversal",
                "receipt.approve_reversal",
                "suspense.resolve",
                "suspense.approve",
                "teller_transaction.approve",
                "reconciliation_exception.resolve",
                "file_profile.manage",
                "settlement_account.approve",
                "settlement_account.propose",
                "settlement_account.view",
                "share_account.view",
                "share_movement.post",
                "share_movement.reverse",
                "dividend.approve",
                "dividend.prepare",
                "dividend.view",
                "share_offset.approve",
                "share_offset.request",
                "bosa_deposit.approve",
                "bosa_deposit.maintain",
                "bosa_deposit.offset",
                "bosa_deposit.view",
                "bosa_interest.approve",
                "bosa_interest.prepare",
                "bosa_product.approve",
                "bosa_product.propose",
                "bosa_product.view",
                "savings.approve",
                "savings.maintain",
                "loan_policy.view",
                "loan_policy.propose",
                "loan_policy.approve",
                "loan_insider.view",
                "loan_insider.propose",
                "loan_insider.approve",
                "core_capital.view",
                "core_capital.propose",
                "core_capital.approve",
                "loan.view",
                "loan_finances.view",
                "loan.appraise",
                "loan.recommend",
                "loan.approve",
                "loan.committee_approve",
                "loan.board_approve",
                "loan.disburse",
                "loan_product.view",
                "loan_product.propose",
                "loan_application.capture",
                "loan.offset",
                "credit_risk.view",
                "guarantee.view",
                "guarantee.capture",
                "guarantee.approve",
                "loan_waiver.approve",
                "loan_waiver.request",
                "loan_product.approve",
                "savings.offset",
                "savings.transfer",
                "savings.withdraw",
                "unclaimed_asset.approve",
                "unclaimed_asset.manage",
                "savings.view",
                "savings_product.approve",
                "savings_product.propose",
                "savings_product.view",
                "share_product.approve",
                "share_product.propose",
                "share_product.view",
                "share_transfer.approve",
                "share_transfer.request",
                "tenant.activate",
                "tenant.approve",
                "tenant.bootstrap_retry",
                "tenant.create",
                "tenant.deprovision",
                "tenant.reactivate",
                "tenant.reject",
                "tenant.submit_for_approval",
                "tenant.suspend",
                "tenant.update_draft",
                "tenant.view",
                "tenant_data_key.rotate",
                "tenant_data_key.view",
                "tenant_setting.manage_platform",
                "user.activate",
                "user.approve",
                "user.assign_branch",
                "user.assign_role",
                "user.assign_self",
                "user.deactivate",
                "user.invite",
                "user.revoke_branch",
                "user.revoke_role",
                "user.suspend",
                "user.update",
                "user.view",
            )
    }
}

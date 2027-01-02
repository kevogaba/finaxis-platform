package com.finaxis.platform.iam

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.lifecycle.adapter.outbound.persistence.OrganisationBootstrapDefaults
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The permission catalogue's own metadata, as `V22__permission_catalogue_metadata.sql` migrated
 * it (ADR 0030, decisions 7 and 8): every code's `kind` and `grant_scope`, and the
 * `permission_view_requirement` pairings of each mutation with the views it implies.
 *
 * A kind constraint cannot be a `CHECK` across two tables and the repository admits no trigger
 * (ADR 0024), so this test is where the kinds are enforced. A new permission migration that adds a
 * code and forgets to classify or pair it fails here. It also asserts, ahead of the runtime
 * enforcement, that no seeded role bundle holds a mutation without the views it requires.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PermissionCatalogueMetadataTests(
    private val jdbcTemplate: JdbcTemplate,
) {
    private val catalogue: Map<String, CatalogueRow> by lazy { loadCatalogue() }

    private val requirements: Map<String, Set<String>> by lazy { loadRequirements() }

    @Test
    fun `every permission row carries a kind and a grant scope`() {
        assertEquals(
            0L,
            jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM permission WHERE kind IS NULL OR grant_scope IS NULL",
                Long::class.java,
            ),
        )
        assertEquals(CATALOGUE_SIZE, catalogue.size, "the live catalogue is 244 codes")
        assertTrue(catalogue.values.all { it.kind in KINDS && it.grantScope in SCOPES })
    }

    @Test
    fun `the catalogue holds the pinned number of views, context codes and mutations`() {
        val byKind = catalogue.values.groupingBy { it.kind }.eachCount()

        assertEquals(VIEW_COUNT, byKind["VIEW"])
        assertEquals(CONTEXT_COUNT, byKind["CONTEXT"])
        assertEquals(MUTATION_COUNT, byKind["MUTATION"])
    }

    @Test
    fun `the context codes are the two selections and the platform setting`() {
        assertEquals(
            setOf(
                "auth.select_organisation",
                "auth.select_branch",
                "tenant_setting.manage_platform",
            ),
            codesOfKind("CONTEXT"),
        )
    }

    @Test
    fun `a view is a code that ends in view, or the own profile read, and nothing else is`() {
        val expected =
            catalogue.keys.filter { it.endsWith(".view") || it == "iam.profile.read" }.toSet()

        assertEquals(expected, codesOfKind("VIEW"))
    }

    @Test
    fun `twenty five codes are platform scope and one hundred and twenty two are tenant scope`() {
        assertEquals(PLATFORM_CODES, codesOfScope("PLATFORM"))
        assertEquals(TENANT_SCOPE_COUNT, codesOfScope("TENANT").size)
        assertEquals(PLATFORM_SCOPE_COUNT, codesOfScope("PLATFORM").size)
    }

    @Test
    fun `every mutation requires at least one view and a view or context code requires none`() {
        val unpaired = codesOfKind("MUTATION").filter { requirements[it].isNullOrEmpty() }
        val paired = (codesOfKind("VIEW") + codesOfKind("CONTEXT")).filter { it in requirements }

        assertEquals(emptyList(), unpaired.sorted(), "mutations with no required view")
        assertEquals(emptyList(), paired.sorted(), "view or context codes that require something")
    }

    @Test
    fun `every required permission is a view`() {
        val nonViews =
            requirements.flatMap { (code, views) ->
                views.filter { catalogue.getValue(it).kind != "VIEW" }.map { "$code -> $it" }
            }

        assertEquals(emptyList(), nonViews.sorted())
    }

    @Test
    fun `an active mutation requires only active views`() {
        val inactive =
            requirements.flatMap { (code, views) ->
                if (catalogue.getValue(code).status != "ACTIVE") {
                    emptyList()
                } else {
                    views
                        .filter { catalogue.getValue(it).status != "ACTIVE" }
                        .map { "$code -> $it" }
                }
            }

        assertEquals(emptyList(), inactive.sorted())
    }

    @Test
    fun `a deprecated mutation may still be paired with a view`() {
        assertEquals("DEPRECATED", catalogue.getValue("branch.activate").status)
        assertEquals(setOf("branch.view"), requirements["branch.activate"])
    }

    @Test
    fun `the full pairing table is locked, so moving a pairing fails`() {
        assertEquals(EXPECTED_REQUIREMENTS.toSortedMap(), requirements.toSortedMap())
        assertEquals(MUTATION_COUNT, EXPECTED_REQUIREMENTS.size)
        assertEquals(
            MUTATION_COUNT + EXTRA_VIEW_COUNT,
            EXPECTED_REQUIREMENTS.values.sumOf { it.size },
        )
    }

    @Test
    fun `the owner's accepted pairings are exactly the seeded ones`() {
        assertEquals(setOf("membership.view", "user.view"), requirements["user.invite"])
        assertEquals(setOf("branch_assignment.view"), requirements["user.assign_branch"])
        assertEquals(setOf("branch_assignment.view"), requirements["user.revoke_branch"])
        assertEquals(setOf("role_assignment.view"), requirements["user.assign_role"])
        assertEquals(setOf("role_assignment.view"), requirements["user.revoke_role"])
        assertEquals(setOf("role.view"), requirements["role.assign_permission"])
        assertEquals(setOf("role.view"), requirements["role.remove_permission"])
        assertEquals(setOf("tenant.view"), requirements["tenant.activate"])
        assertEquals(setOf("branch.view"), requirements["branch.approve"])
        assertEquals(setOf("journal.view"), requirements["journal.post_prior_period"])
        assertEquals(setOf("journal.view"), requirements["journal.create_manual"])
        assertEquals(setOf("posting_rule.view"), requirements["posting_rule.create"])
        assertEquals(setOf("posting_rule.view"), requirements["posting_rule.update"])
        assertEquals(setOf("membership.view"), requirements["user.approve"])
        assertEquals(setOf("business_date.view"), requirements["cob.start"])
        assertEquals(
            setOf("gl_account.view", "journal.view"),
            requirements["accounting_draft.cancel"],
        )
        assertEquals(
            MUTATION_COUNT + EXTRA_VIEW_COUNT,
            requirements.values.sumOf { it.size },
            "one pairing per mutation, plus the second view of user.invite and of " +
                "accounting_draft.cancel, the second and third of fx_revaluation.run, the " +
                "second view of each account-mapping mutation, and the second view of each " +
                "opening-balance mutation that needs one (V71) and of each appropriation " +
                "mutation (V74), of each member-payout-account mutation (V116) of " +
                "receipt.record (V117), of the maintain mutation of each deposit family (V127) " +
                "and of loan_application.capture (V140), and the second and third of " +
                "guarantee.capture (V150)",
        )
    }

    @Test
    fun `platform roles seeded by migration hold no mutation without its views`() {
        assertEquals(
            emptyMap(),
            violations(heldBySeededRole(PLATFORM_SUPER_ADMIN_ID)),
            "PLATFORM_SUPER_ADMIN",
        )
        assertEquals(
            emptyMap(),
            violations(heldBySeededRole(PLATFORM_SUPPORT_ID)),
            "PLATFORM_SUPPORT",
        )
    }

    @Test
    fun `every explicit default bundle holds a mutation only with its views`() {
        // TENANT_ADMIN is derived from grant_scope (SeededRolesDriftTests checks it on a
        // provisioned tenant); the other bundles are explicit lists, checked here against the
        // catalogue itself.
        val byRole =
            OrganisationBootstrapDefaults.EXPLICIT_ROLE_PERMISSIONS.mapValues { (_, codes) ->
                violations(codes.filter { catalogue[it]?.status == "ACTIVE" }.toSet())
            }

        assertEquals(
            OrganisationBootstrapDefaults.EXPLICIT_ROLE_PERMISSIONS.keys
                .associateWith { emptyMap<String, Set<String>>() },
            byRole,
        )
    }

    @Test
    fun `every explicit default bundle names only active tenant-scope codes and no break-glass`() {
        // grantPermissions silently skips a code that is missing or not ACTIVE, so a typo in a
        // bundle would grant nothing and nobody would notice: the bundle side is checked against
        // the catalogue, not against what was granted.
        val problems =
            OrganisationBootstrapDefaults.EXPLICIT_ROLE_PERMISSIONS.flatMap { (role, codes) ->
                codes.mapNotNull { code ->
                    val row = catalogue[code]
                    when {
                        row == null -> "$role: $code is not in the catalogue"
                        row.status != "ACTIVE" -> "$role: $code is ${row.status}"
                        row.grantScope != "TENANT" -> "$role: $code is ${row.grantScope} scope"
                        code in BREAK_GLASS -> "$role: $code is a break-glass code"
                        else -> null
                    }
                }
            }

        assertEquals(emptyList(), problems)
    }

    @Test
    fun `the bootstrap tenant administrator role holds a mutation only with its views`() {
        // Strict now. V22 reported this against an allow-list because local-admin held 33 of 67
        // codes in a shape the rule had not been checked against; V23 gives it every
        // tenant-scope code, views included, so the allow-list is gone. A future grant that breaks
        // the rule fails here instead of being listed.
        assertEquals(
            emptyMap(),
            violations(heldBySeededRole(LOCAL_ADMIN_ROLE_ID)),
            "bootstrap tenant local-admin",
        )
    }

    private fun violations(held: Set<String>): Map<String, Set<String>> =
        requirements
            .filterKeys { it in held }
            .flatMap { (mutation, views) -> (views - held).map { view -> view to mutation } }
            .groupBy({ it.first }, { it.second })
            .mapValues { it.value.toSet() }
            .toSortedMap()

    private fun heldBySeededRole(roleId: String): Set<String> =
        jdbcTemplate
            .queryForList(
                """
                SELECT p.permission_code
                FROM role_permission rp
                JOIN permission p ON p.id = rp.permission_id AND p.status = 'ACTIVE'
                WHERE rp.role_id = ?::uuid
                """.trimIndent(),
                String::class.java,
                roleId,
            ).filterNotNull()
            .toSet()

    private fun codesOfKind(kind: String): Set<String> =
        catalogue.filterValues { it.kind == kind }.keys

    private fun codesOfScope(scope: String): Set<String> =
        catalogue.filterValues { it.grantScope == scope }.keys

    private fun loadCatalogue(): Map<String, CatalogueRow> =
        jdbcTemplate
            .queryForList("SELECT permission_code, kind, grant_scope, status FROM permission")
            .associate {
                it["permission_code"] as String to
                    CatalogueRow(
                        it["kind"] as String?,
                        it["grant_scope"] as String?,
                        it["status"] as String,
                    )
            }

    private fun loadRequirements(): Map<String, Set<String>> =
        jdbcTemplate
            .queryForList(
                """
                SELECT m.permission_code AS mutation, v.permission_code AS view
                FROM permission_view_requirement r
                JOIN permission m ON m.id = r.permission_id
                JOIN permission v ON v.id = r.required_view_permission_id
                """.trimIndent(),
            ).groupBy({ it["mutation"] as String }, { it["view"] as String })
            .mapValues { it.value.toSet() }

    private data class CatalogueRow(
        val kind: String?,
        val grantScope: String?,
        val status: String,
    )

    private companion object {
        const val CATALOGUE_SIZE = 244
        const val VIEW_COUNT = 57
        const val CONTEXT_COUNT = 3
        const val EXTRA_VIEW_COUNT = 21
        const val MUTATION_COUNT = 184
        const val PLATFORM_SCOPE_COUNT = 26
        const val TENANT_SCOPE_COUNT = 218

        /** The complete pairing table of `V22`: mutation code to the views it requires. */
        val EXPECTED_REQUIREMENTS: Map<String, Set<String>> =
            mapOf(
                "tenant.create" to setOf("tenant.view"),
                "user.update" to setOf("user.view"),
                "membership.update" to setOf("membership.view"),
                "tenant.update_draft" to setOf("tenant.view"),
                "tenant.submit_for_approval" to setOf("tenant.view"),
                "tenant.approve" to setOf("tenant.view"),
                "tenant.reject" to setOf("tenant.view"),
                "tenant.activate" to setOf("tenant.view"),
                "tenant.suspend" to setOf("tenant.view"),
                "tenant.reactivate" to setOf("tenant.view"),
                "tenant.deprovision" to setOf("tenant.view"),
                "tenant.bootstrap_retry" to setOf("tenant.view"),
                "branch.create" to setOf("branch.view"),
                "branch.update" to setOf("branch.view"),
                "branch.approve" to setOf("branch.view"),
                "branch.activate" to setOf("branch.view"),
                "branch.suspend" to setOf("branch.view"),
                "branch.reactivate" to setOf("branch.view"),
                "branch.close" to setOf("branch.view"),
                "user.invite" to setOf("membership.view", "user.view"),
                "user.approve" to setOf("membership.view"),
                "user.activate" to setOf("user.view"),
                "user.suspend" to setOf("user.view"),
                "user.deactivate" to setOf("user.view"),
                "user.assign_branch" to setOf("branch_assignment.view"),
                "user.revoke_branch" to setOf("branch_assignment.view"),
                "user.assign_role" to setOf("role_assignment.view"),
                "user.assign_self" to setOf("user.view"),
                "user.revoke_role" to setOf("role_assignment.view"),
                "membership.suspend" to setOf("membership.view"),
                "membership.reactivate" to setOf("membership.view"),
                "membership.revoke" to setOf("membership.view"),
                "role.create" to setOf("role.view"),
                "role.update" to setOf("role.view"),
                "role.activate" to setOf("role.view"),
                "role.deactivate" to setOf("role.view"),
                "role.archive" to setOf("role.view"),
                "audit.export" to setOf("audit.view"),
                "role.assign_permission" to setOf("role.view"),
                "role.remove_permission" to setOf("role.view"),
                "settings.update" to setOf("settings.view"),
                "business_date.advance" to setOf("business_date.view"),
                "business_date.reopen" to setOf("business_date.view"),
                "cob.start" to setOf("business_date.view"),
                "cob.complete" to setOf("business_date.view"),
                "gl_account.create" to setOf("gl_account.view"),
                "gl_account.update" to setOf("gl_account.view"),
                "gl_account.submit" to setOf("gl_account.view"),
                "gl_account.approve" to setOf("gl_account.view"),
                "gl_account.deactivate" to setOf("gl_account.view"),
                "fiscal_period.open" to setOf("fiscal_period.view"),
                "fiscal_period.close" to setOf("fiscal_period.view"),
                "fiscal_period.reopen" to setOf("fiscal_period.view"),
                "fiscal_period.lock" to setOf("fiscal_period.view"),
                "journal.create_manual" to setOf("journal.view"),
                "journal.submit" to setOf("journal.view"),
                "journal.approve" to setOf("journal.view"),
                "journal.reverse" to setOf("journal.view"),
                "journal.post_prior_period" to setOf("journal.view"),
                "journal.post_inter_branch" to setOf("journal.view"),
                "posting_rule.create" to setOf("posting_rule.view"),
                "posting_rule.update" to setOf("posting_rule.view"),
                "posting_rule.submit" to setOf("posting_rule.view"),
                "posting_rule.approve" to setOf("posting_rule.view"),
                "reconciliation.run" to setOf("reconciliation.view"),
                "reconciliation.resolve" to setOf("reconciliation.view"),
                "accounting_report.export" to setOf("accounting_report.view"),
                "accounting_draft.cancel" to setOf("gl_account.view", "journal.view"),
                "exchange_rate.propose" to setOf("exchange_rate.view"),
                "exchange_rate.approve" to setOf("exchange_rate.view"),
                "exchange_rate_tolerance.propose" to setOf("exchange_rate.view"),
                "exchange_rate_tolerance.approve" to setOf("exchange_rate.view"),
                "balance_watch_threshold.propose" to setOf("gl_account.view"),
                "balance_watch_threshold.approve" to setOf("gl_account.view"),
                "account_mapping.propose" to setOf("account_mapping.view", "gl_account.view"),
                "account_mapping.approve" to setOf("account_mapping.view", "gl_account.view"),
                "fx_revaluation.run" to
                    setOf("fx_revaluation.view", "gl_account.view", "journal.view"),
                "regulatory_pack.propose" to setOf("regulatory_pack.view"),
                "regulatory_pack.approve" to setOf("regulatory_pack.view"),
                "tenant_data_key.rotate" to setOf("tenant_data_key.view"),
                "background_job.rerun" to setOf("background_job.view"),
                "maker_checker_switch.disable" to setOf("settings.view"),
                "market_holiday.manage" to setOf("business_calendar.view"),
                "notification_default_template.manage" to setOf("notification_template.view"),
                "business_calendar.propose" to setOf("business_calendar.view"),
                "business_calendar.approve" to setOf("business_calendar.view"),
                "authority_limit.propose" to setOf("authority_limit.view"),
                "authority_limit.approve" to setOf("authority_limit.view"),
                "regulatory_binding.request" to setOf("regulatory_pack.view"),
                "regulatory_binding.approve" to setOf("regulatory_pack.view"),
                "chart_template.adopt" to setOf("gl_account.view"),
                "chart_template.approve" to setOf("gl_account.view"),
                "opening_balance.prepare" to setOf("opening_balance.view", "gl_account.view"),
                "opening_balance.approve" to setOf("opening_balance.view", "journal.view"),
                "opening_balance.reverse" to setOf("opening_balance.view", "journal.view"),
                "appropriation.prepare" to setOf("appropriation.view", "gl_account.view"),
                "appropriation.approve" to setOf("appropriation.view", "journal.view"),
                "member.capture" to setOf("member.view"),
                "member.approve" to setOf("member.view"),
                "member_identity.verify" to setOf("member.view"),
                "member_change.approve" to setOf("member.view"),
                "member_status.change" to setOf("member.view"),
                "member_status.approve" to setOf("member.view"),
                "member.import" to setOf("member.view"),
                "member.import_approve" to setOf("member.view"),
                "member_exit.approve" to setOf("member.view"),
                "employer.manage" to setOf("employer.view"),
                "employer.approve" to setOf("employer.view"),
                "member_consent.record" to setOf("member.view"),
                "data_subject_request.manage" to setOf("data_subject_request.view"),
                "data_subject_request.approve" to setOf("data_subject_request.view"),
                "bylaw.propose" to setOf("bylaw.view"),
                "bylaw.approve" to setOf("bylaw.view"),
                "notification_template.manage" to setOf("notification_template.view"),
                "settlement_account.propose" to setOf("settlement_account.view"),
                "settlement_account.approve" to setOf("settlement_account.view"),
                "file_profile.manage" to setOf("settlement_account.view"),
                "till.manage" to setOf("till.view"),
                "till_session.operate" to setOf("till.view"),
                "till_session.supervise" to setOf("till.view"),
                "cash_transfer.request" to setOf("till.view"),
                "cash_transfer.approve" to setOf("till.view"),
                "statement.import" to setOf("statement.view"),
                "payout.prepare" to setOf("payout.view"),
                "payout.approve" to setOf("payout.view"),
                "member_payout_account.propose" to setOf("payout.view", "member.view"),
                "member_payout_account.approve" to setOf("payout.view", "member.view"),
                "checkoff.prepare" to setOf("checkoff.view"),
                "checkoff.approve" to setOf("checkoff.view"),
                "day_end.carry_forward" to setOf("statement.view"),
                "business_date.override" to setOf("business_date.view"),
                "receipt.record" to setOf("receipt.view", "member.view"),
                "receipt.request_reversal" to setOf("receipt.view"),
                "receipt.approve_reversal" to setOf("receipt.view"),
                "suspense.resolve" to setOf("receipt.view"),
                "suspense.approve" to setOf("receipt.view"),
                "teller_transaction.approve" to setOf("till.view"),
                "reconciliation_exception.resolve" to setOf("statement.view"),
                "bosa_product.propose" to setOf("bosa_product.view"),
                "bosa_product.approve" to setOf("bosa_product.view"),
                "savings_product.propose" to setOf("savings_product.view"),
                "savings_product.approve" to setOf("savings_product.view"),
                "bosa_deposit.maintain" to setOf("bosa_deposit.view", "member.view"),
                "bosa_deposit.approve" to setOf("bosa_deposit.view"),
                "bosa_deposit.offset" to setOf("bosa_deposit.view"),
                "savings.offset" to setOf("savings.view"),
                "loan_policy.propose" to setOf("loan_policy.view"),
                "loan_policy.approve" to setOf("loan_policy.view"),
                "loan_insider.propose" to setOf("loan_insider.view", "member.view"),
                "loan_insider.approve" to setOf("loan_insider.view"),
                "core_capital.propose" to setOf("core_capital.view"),
                "core_capital.approve" to setOf("core_capital.view"),
                "loan_application.capture" to setOf("loan.view", "member.view"),
                "loan.appraise" to setOf("loan.view", "loan_finances.view"),
                "loan.recommend" to setOf("loan.view"),
                "loan.approve" to setOf("loan.view"),
                "loan.committee_approve" to setOf("loan.view"),
                "loan.board_approve" to setOf("loan.view"),
                "loan.disburse" to setOf("loan.view"),
                "loan.offset" to setOf("loan.view"),
                "loan_waiver.request" to setOf("loan.view"),
                "loan_waiver.approve" to setOf("loan.view"),
                "guarantee.capture" to setOf("guarantee.view", "loan.view", "member.view"),
                "guarantee.approve" to setOf("guarantee.view"),
                "loan_product.propose" to setOf("loan_product.view"),
                "loan_product.approve" to setOf("loan_product.view"),
                "bosa_interest.prepare" to setOf("bosa_deposit.view"),
                "bosa_interest.approve" to setOf("bosa_deposit.view"),
                "savings.maintain" to setOf("savings.view", "member.view"),
                "savings.approve" to setOf("savings.view"),
                "savings.transfer" to setOf("savings.view"),
                "savings.withdraw" to setOf("savings.view"),
                "unclaimed_asset.manage" to setOf("savings.view"),
                "unclaimed_asset.approve" to setOf("savings.view"),
                "share_product.propose" to setOf("share_product.view"),
                "share_product.approve" to setOf("share_product.view"),
                "share_movement.post" to setOf("share_account.view"),
                "share_movement.reverse" to setOf("share_account.view"),
                "share_transfer.request" to setOf("share_account.view"),
                "share_transfer.approve" to setOf("share_account.view"),
                "share_offset.request" to setOf("share_account.view"),
                "share_offset.approve" to setOf("share_account.view"),
                "dividend.prepare" to setOf("dividend.view"),
                "dividend.approve" to setOf("dividend.view"),
            )

        val KINDS = setOf("VIEW", "MUTATION", "CONTEXT")
        val SCOPES = setOf("TENANT", "PLATFORM")

        const val PLATFORM_SUPER_ADMIN_ID = "50000000-0000-0000-0000-000000000001"
        const val PLATFORM_SUPPORT_ID = "50000000-0000-0000-0000-000000000002"
        const val LOCAL_ADMIN_ROLE_ID = "77777777-7777-7777-7777-777777777777"

        val BREAK_GLASS =
            setOf(
                "fiscal_period.reopen",
                "fiscal_period.lock",
                "journal.post_prior_period",
                "accounting_draft.cancel",
                "opening_balance.reverse",
            )

        val PLATFORM_CODES =
            setOf(
                "tenant.create",
                "tenant.update_draft",
                "tenant.submit_for_approval",
                "tenant.approve",
                "tenant.reject",
                "tenant.activate",
                "tenant.suspend",
                "tenant.reactivate",
                "tenant.deprovision",
                "tenant.bootstrap_retry",
                "user.activate",
                "user.suspend",
                "user.deactivate",
                "user.update",
                "tenant_setting.manage_platform",
                "regulatory_pack.view",
                "regulatory_pack.propose",
                "regulatory_pack.approve",
                "tenant_data_key.view",
                "tenant_data_key.rotate",
                "background_job.view",
                "background_job.rerun",
                "market_holiday.manage",
                "notification_default_template.manage",
                "regulatory_binding.request",
                "regulatory_binding.approve",
            )
    }
}

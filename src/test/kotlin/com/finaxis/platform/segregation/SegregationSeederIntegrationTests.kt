package com.finaxis.platform.segregation

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.iam.application.port.outbound.AppPrincipalLookup
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.context.ApplicationContext
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The seeded pair of the segregation suite (#514, decision L): each tenant holds one row of every
 * resource kind and each row belongs to it; B's journal sits on B's account and carries B's
 * marker; the two tenants share no id; the markers differ and sit in their own organisation's
 * display name; and the pair is seeded once per context.
 */
@SegregationTest
class SegregationSeederIntegrationTests(
    private val context: ApplicationContext,
    private val database: IsolatedPostgresDatabase,
) {
    private val seeder by lazy {
        SegregationSeeder(SeedingServices.of(context), database)
    }

    @Test
    fun `each tenant has one id per resource kind and each row belongs to it`() {
        val pair = seeder.tenants()

        assertEquals(ResourceKind.entries.toSet(), KIND_TABLE.keys)
        for (tenant in listOf(pair.a, pair.b)) {
            assertEquals(
                ResourceKind.entries.toSet(),
                tenant.ids.keys,
                "kinds for ${tenant.marker}",
            )
            for (kind in ResourceKind.entries) {
                val locator = KIND_TABLE.getValue(kind)
                assertTrue(
                    belongsTo(locator, tenant.id(kind), tenant.organisationId),
                    "${tenant.marker}: the $kind row is not in its organisation",
                )
            }
        }
    }

    @Test
    fun `B's journal is on B's account and carries B's marker`() {
        val pair = seeder.tenants()
        val journal = pair.b.id(ResourceKind.JOURNAL)
        val account = pair.b.id(ResourceKind.GL_ACCOUNT)

        val onAccount =
            database.ownerDsl.fetchExists(
                DSL
                    .selectOne()
                    .from(JOURNAL_LINE)
                    .where(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(journal))
                    .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(account)),
            )
        val narrative =
            database.ownerDsl
                .select(JOURNAL_ENTRY.NARRATIVE)
                .from(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ID.eq(journal))
                .fetchOne(JOURNAL_ENTRY.NARRATIVE)

        assertTrue(onAccount, "B's journal has no line on B's account")
        assertTrue(narrative?.contains(pair.b.marker) == true, "B's journal lacks B's marker")
    }

    @Test
    fun `the two tenants share no id`() {
        val pair = seeder.tenants()

        assertEquals(emptySet(), pair.a.allIds intersect pair.b.allIds)
    }

    @Test
    fun `each administrator's token subject resolves to that administrator`() {
        val lookup = context.getBean(AppPrincipalLookup::class.java)

        for (tenant in listOf(seeder.tenants().a, seeder.tenants().b)) {
            val principal = lookup.findPrincipalUserByKeycloakSubject(tenant.adminSubject)

            assertEquals(tenant.adminUserId, principal?.id, "${tenant.marker}: subject")
        }
    }

    @Test
    fun `the markers differ and appear in their own organisation's display name`() {
        val pair = seeder.tenants()

        assertTrue(pair.a.marker != pair.b.marker)
        assertEquals(pair.a.marker, displayNameOf(pair.a.organisationId).substringBefore(" "))
        assertEquals(pair.b.marker, displayNameOf(pair.b.organisationId).substringBefore(" "))
        assertTrue(pair.b.marker !in displayNameOf(pair.a.organisationId))
    }

    @Test
    fun `the control account is a control account and the cash account is not`() {
        val tenant = seeder.tenants().b

        assertTrue(isControlAccount(tenant.id(ResourceKind.CONTROL_ACCOUNT)), "control account")
        assertEquals(false, isControlAccount(tenant.id(ResourceKind.GL_ACCOUNT)), "cash account")
    }

    @Test
    fun `the expense account is a second account of the tenant`() {
        val tenant = seeder.tenants().b
        val expense = UUID.fromString(checkNotNull(tenant.values["expense_account_id"]))
        val locator = KIND_TABLE.getValue(ResourceKind.GL_ACCOUNT)

        assertTrue(expense != tenant.id(ResourceKind.GL_ACCOUNT), "expense equals cash")
        assertTrue(belongsTo(locator, expense, tenant.organisationId), "expense is not B's")
    }

    @Test
    fun `the business date is recorded in the tenant's own format and parses back`() {
        for (tenant in listOf(seeder.tenants().a, seeder.tenants().b)) {
            val recorded = checkNotNull(tenant.values[BUSINESS_DATE_KEY])

            assertTrue(DATE_SHAPE.matches(recorded), "${tenant.marker}: $recorded")
            assertEquals(recorded, tenant.businessDate().format(BUSINESS_DATE_FORMAT))
        }
    }

    @Test
    fun `the entry number recorded for the journal is a number`() {
        val entry = checkNotNull(seeder.tenants().b.values["entry_number"])

        assertTrue(entry.toLongOrNull() != null, "entry number is not a number")
    }

    @Test
    fun `seeding twice in one context returns the same pair`() {
        val first = seeder.tenants()
        val second = seeder.tenants()
        val other = SegregationSeeder(SeedingServices.of(context), database)

        assertEquals(first, second)
        assertEquals(first, other.tenants())
    }

    /** Whether the row of [locator] named by [id] sits in [organisation]. */
    private fun belongsTo(
        locator: Locator,
        id: UUID,
        organisation: UUID,
    ): Boolean {
        val condition =
            DSL
                .field(DSL.name(locator.idColumn))
                .eq(id)
                .and(DSL.field(DSL.name(locator.organisationColumn)).eq(organisation))
        return database.ownerDsl.fetchExists(
            DSL.selectOne().from(DSL.table(DSL.name(locator.table))).where(condition),
        )
    }

    /** Whether the GL account [account] is flagged as a control account. */
    private fun isControlAccount(account: UUID): Boolean =
        checkNotNull(
            database.ownerDsl
                .select(GL_ACCOUNT.IS_CONTROL_ACCOUNT)
                .from(GL_ACCOUNT)
                .where(GL_ACCOUNT.ID.eq(account))
                .fetchOne(GL_ACCOUNT.IS_CONTROL_ACCOUNT),
        )

    private fun displayNameOf(organisation: UUID): String =
        checkNotNull(
            database.ownerDsl
                .select(ORGANISATION.DISPLAY_NAME)
                .from(ORGANISATION)
                .where(ORGANISATION.ID.eq(organisation))
                .fetchOne(ORGANISATION.DISPLAY_NAME),
        )

    /** Where a kind's row lives: its table, its id column and its organisation column. */
    private data class Locator(
        val table: String,
        val idColumn: String,
        val organisationColumn: String,
    )

    private companion object {
        /** The shape of a recorded business date: `dd-MM-yyyy`. */
        val DATE_SHAPE = Regex("\\d{2}-\\d{2}-\\d{4}")

        /**
         * Each kind's table and columns. A user has no organisation column of its own, so it is
         * found through its membership, whose `user_id` names it.
         */
        val KIND_TABLE: Map<ResourceKind, Locator> =
            mapOf(
                ResourceKind.ORGANISATION to Locator("organisation", "id", "id"),
                ResourceKind.BRANCH to Locator("branch", "id", "organisation_id"),
                ResourceKind.USER to
                    Locator("user_organisation_membership", "user_id", "organisation_id"),
                ResourceKind.MEMBERSHIP to
                    Locator("user_organisation_membership", "id", "organisation_id"),
                ResourceKind.ROLE to Locator("role", "id", "organisation_id"),
                ResourceKind.ROLE_PERMISSION to
                    Locator("role_permission", "id", "organisation_id"),
                ResourceKind.ROLE_ASSIGNMENT to
                    Locator("user_role_assignment", "id", "organisation_id"),
                ResourceKind.BRANCH_ASSIGNMENT to
                    Locator("user_branch_assignment", "id", "organisation_id"),
                ResourceKind.CLOSURE to
                    Locator("business_calendar_closure", "id", "organisation_id"),
                ResourceKind.BUSINESS_DATE_OVERRIDE to
                    Locator("business_date_override", "id", "organisation_id"),
                ResourceKind.SWITCH_REQUEST to
                    Locator("maker_checker_switch_request", "id", "organisation_id"),
                ResourceKind.AUTHORITY_LIMIT to Locator("authority_limit", "id", "organisation_id"),
                ResourceKind.BYLAW_VERSION to
                    Locator("bylaw_policy_version", "id", "organisation_id"),
                ResourceKind.NOTIFICATION_TEMPLATE to
                    Locator("notification_template", "id", "organisation_id"),
                ResourceKind.FILE_PROFILE to Locator("file_profile", "id", "organisation_id"),
                ResourceKind.PAYOUT_FILE_PROFILE to
                    Locator("file_profile", "id", "organisation_id"),
                ResourceKind.SETTLEMENT_ACCOUNT to
                    Locator("settlement_account", "id", "organisation_id"),
                ResourceKind.TILL to Locator("till", "id", "organisation_id"),
                ResourceKind.VAULT to Locator("till", "id", "organisation_id"),
                ResourceKind.TILL_SESSION to Locator("till_session", "id", "organisation_id"),
                ResourceKind.CASH_TRANSFER to Locator("cash_transfer", "id", "organisation_id"),
                ResourceKind.TREASURY_TRANSFER to
                    Locator("cash_transfer", "id", "organisation_id"),
                ResourceKind.STATEMENT_IMPORT to
                    Locator("statement_import", "id", "organisation_id"),
                ResourceKind.STATEMENT_LINE to
                    Locator("statement_line", "id", "organisation_id"),
                ResourceKind.MEMBER_PAYOUT_ACCOUNT to
                    Locator("member_payout_account", "id", "organisation_id"),
                ResourceKind.PAYOUT to
                    Locator("payout_instruction", "id", "organisation_id"),
                ResourceKind.PAYOUT_BATCH to
                    Locator("payout_batch", "id", "organisation_id"),
                ResourceKind.EXPORTED_PAYOUT_BATCH to
                    Locator("payout_batch", "id", "organisation_id"),
                ResourceKind.RECEIPT to Locator("receipt", "id", "organisation_id"),
                ResourceKind.CHEQUE to Locator("cheque", "id", "organisation_id"),
                ResourceKind.RECEIPT_REVERSAL to
                    Locator("receipt_reversal", "id", "organisation_id"),
                ResourceKind.SUSPENSE_ITEM to Locator("suspense_item", "id", "organisation_id"),
                ResourceKind.SUSPENSE_RESOLUTION to
                    Locator("suspense_resolution", "id", "organisation_id"),
                ResourceKind.RECONCILIATION_EXCEPTION to
                    Locator("reconciliation_exception", "id", "organisation_id"),
                ResourceKind.DAY_END_CARRY_FORWARD to
                    Locator("day_end_carry_forward", "id", "organisation_id"),
                ResourceKind.TELLER_APPROVAL to Locator("teller_approval", "id", "organisation_id"),
                ResourceKind.CHECKOFF_FILE_PROFILE to
                    Locator("file_profile", "id", "organisation_id"),
                ResourceKind.CHECKOFF_CYCLE to
                    Locator("checkoff_cycle", "id", "organisation_id"),
                ResourceKind.OPEN_CHECKOFF_CYCLE to
                    Locator("checkoff_cycle", "id", "organisation_id"),
                ResourceKind.CHECKOFF_REMITTANCE to
                    Locator("checkoff_remittance", "id", "organisation_id"),
                ResourceKind.CHECKOFF_REMITTANCE_LINE to
                    Locator("checkoff_remittance_line", "id", "organisation_id"),
                ResourceKind.SHARE_PRODUCT to Locator("share_product", "id", "organisation_id"),
                ResourceKind.SHARE_PRODUCT_VERSION to
                    Locator("share_product_version", "id", "organisation_id"),
                ResourceKind.BOSA_PRODUCT to
                    Locator("deposit_product", "id", "organisation_id"),
                ResourceKind.BOSA_PRODUCT_VERSION to
                    Locator("deposit_product_version", "id", "organisation_id"),
                ResourceKind.SAVINGS_PRODUCT to
                    Locator("deposit_product", "id", "organisation_id"),
                ResourceKind.SAVINGS_PRODUCT_VERSION to
                    Locator("deposit_product_version", "id", "organisation_id"),
                ResourceKind.BOSA_ACCOUNT to
                    Locator("deposit_account", "id", "organisation_id"),
                ResourceKind.BOSA_MOVEMENT to
                    Locator("deposit_movement", "id", "organisation_id"),
                ResourceKind.BOSA_CONTRIBUTION_PLAN to
                    Locator("deposit_contribution_plan", "id", "organisation_id"),
                ResourceKind.LOAN_APPROVAL_POLICY to
                    Locator("approval_policy", "id", "organisation_id"),
                ResourceKind.LOAN_PRODUCT to Locator("loan_product", "id", "organisation_id"),
                ResourceKind.LOAN_PRODUCT_VERSION to
                    Locator("loan_product_version", "id", "organisation_id"),
                ResourceKind.LOAN_INSIDER to Locator("loan_insider", "id", "organisation_id"),
                ResourceKind.LOAN_APPLICATION to
                    Locator("loan_application", "id", "organisation_id"),
                ResourceKind.OFFERED_LOAN_APPLICATION to
                    Locator("loan_application", "id", "organisation_id"),
                ResourceKind.DISBURSED_LOAN_APPLICATION to
                    Locator("loan_application", "id", "organisation_id"),
                ResourceKind.LOAN_DOCUMENT to
                    Locator("loan_document", "id", "organisation_id"),
                ResourceKind.LOAN to Locator("loan_account", "id", "organisation_id"),
                ResourceKind.LOAN_WAIVER to
                    Locator("loan_adjustment", "id", "organisation_id"),
                ResourceKind.GUARANTEE to Locator("guarantee", "id", "organisation_id"),
                ResourceKind.LOAN_CHANGE to
                    Locator("loan_restructure", "id", "organisation_id"),
                ResourceKind.LOAN_MOVEMENT to
                    Locator("loan_movement", "id", "organisation_id"),
                ResourceKind.LOAN_DISBURSEMENT to
                    Locator("loan_disbursement", "id", "organisation_id"),
                ResourceKind.CORE_CAPITAL_FIGURE to
                    Locator("core_capital_figure", "id", "organisation_id"),
                ResourceKind.BOSA_HOLD to Locator("deposit_hold", "id", "organisation_id"),
                ResourceKind.BOSA_INTEREST_DECLARATION to
                    Locator("rebate_declaration", "id", "organisation_id"),
                ResourceKind.BOSA_ACCOUNT_REQUEST to
                    Locator("deposit_account_request", "id", "organisation_id"),
                ResourceKind.UNCLAIMED_CASE to
                    Locator("unclaimed_asset_case", "id", "organisation_id"),
                ResourceKind.BOSA_REFUND to
                    Locator("deposit_refund", "id", "organisation_id"),
                ResourceKind.SAVINGS_REFUND to
                    Locator("deposit_refund", "id", "organisation_id"),
                ResourceKind.BOSA_OFFSET to
                    Locator("deposit_offset", "id", "organisation_id"),
                ResourceKind.SAVINGS_OFFSET to
                    Locator("deposit_offset", "id", "organisation_id"),
                ResourceKind.STANDING_INSTRUCTION to
                    Locator("standing_instruction", "id", "organisation_id"),
                ResourceKind.STANDING_INSTRUCTION_RUN to
                    Locator("standing_instruction_run", "id", "organisation_id"),
                ResourceKind.SAVINGS_TERM to Locator("deposit_term", "id", "organisation_id"),
                ResourceKind.SAVINGS_WITHDRAWAL to
                    Locator("savings_withdrawal", "id", "organisation_id"),
                ResourceKind.SAVINGS_ACCOUNT to
                    Locator("deposit_account", "id", "organisation_id"),
                ResourceKind.FIXED_SAVINGS_ACCOUNT to
                    Locator("deposit_account", "id", "organisation_id"),
                ResourceKind.SAVINGS_MOVEMENT to
                    Locator("deposit_movement", "id", "organisation_id"),
                ResourceKind.SAVINGS_INTEREST_RUN to
                    Locator("interest_accrual_run", "id", "organisation_id"),
                ResourceKind.SAVINGS_HOLD to Locator("deposit_hold", "id", "organisation_id"),
                ResourceKind.SAVINGS_ACCOUNT_REQUEST to
                    Locator("deposit_account_request", "id", "organisation_id"),
                ResourceKind.SHARE_ACCOUNT to Locator("share_account", "id", "organisation_id"),
                ResourceKind.DECEASED_SHARE_ACCOUNT to
                    Locator("share_account", "id", "organisation_id"),
                ResourceKind.SHARE_MOVEMENT to Locator("share_movement", "id", "organisation_id"),
                ResourceKind.SHARE_REVERSAL to Locator("share_reversal", "id", "organisation_id"),
                ResourceKind.SHARE_TRANSFER to Locator("share_transfer", "id", "organisation_id"),
                ResourceKind.SHARE_OFFSET to Locator("share_offset", "id", "organisation_id"),
                ResourceKind.DIVIDEND_DECLARATION to
                    Locator("dividend_declaration", "id", "organisation_id"),
                ResourceKind.AUDIT_EVENT to Locator("audit_event", "id", "organisation_id"),
                ResourceKind.MEMBER to Locator("member", "id", "organisation_id"),
                ResourceKind.MEMBER_IDENTIFIER to
                    Locator("member_identifier", "id", "organisation_id"),
                ResourceKind.CHANGED_MEMBER to Locator("member", "id", "organisation_id"),
                ResourceKind.ADMITTED_MEMBER to Locator("member", "id", "organisation_id"),
                ResourceKind.REVIEWED_MEMBER to Locator("member", "id", "organisation_id"),
                ResourceKind.MEMBER_KYC_REVIEW to
                    Locator("kyc_review", "id", "organisation_id"),
                ResourceKind.SUSPENDING_MEMBER to Locator("member", "id", "organisation_id"),
                ResourceKind.EXITING_MEMBER to Locator("member", "id", "organisation_id"),
                ResourceKind.DECEASED_MEMBER to Locator("member", "id", "organisation_id"),
                ResourceKind.MEMBER_EXIT to Locator("member_exit", "id", "organisation_id"),
                ResourceKind.MEMBER_STATUS_REQUEST to
                    Locator("member_status_request", "id", "organisation_id"),
                ResourceKind.ACKNOWLEDGED_MEMBER to
                    Locator("member", "id", "organisation_id"),
                ResourceKind.MEMBER_ACKNOWLEDGEMENT to
                    Locator("member_acknowledgement", "id", "organisation_id"),
                ResourceKind.MEMBER_IMPORT to
                    Locator("member_import_batch", "id", "organisation_id"),
                ResourceKind.MEMBER_CHANGE to
                    Locator("member_revision", "id", "organisation_id"),
                ResourceKind.MEMBER_CHANGE_DOCUMENT to
                    Locator("member_document", "id", "organisation_id"),
                ResourceKind.MEMBER_DOCUMENT to
                    Locator("member_document", "id", "organisation_id"),
                ResourceKind.EMPLOYER to Locator("employer", "id", "organisation_id"),
                ResourceKind.DATA_SUBJECT_REQUEST to
                    Locator("data_subject_request", "id", "organisation_id"),
                ResourceKind.EMPLOYED_MEMBER to Locator("member", "id", "organisation_id"),
                ResourceKind.ENTITY_MEMBER to Locator("member", "id", "organisation_id"),
                ResourceKind.GL_ACCOUNT to Locator("gl_account", "id", "organisation_id"),
                ResourceKind.DRAFT_GL_ACCOUNT to
                    Locator("gl_account", "id", "organisation_id"),
                ResourceKind.CONTROL_ACCOUNT to Locator("gl_account", "id", "organisation_id"),
                ResourceKind.EXPENSE_ACCOUNT to Locator("gl_account", "id", "organisation_id"),
                ResourceKind.FISCAL_YEAR to
                    Locator("accounting_fiscal_year", "id", "organisation_id"),
                ResourceKind.FISCAL_PERIOD to
                    Locator("accounting_fiscal_period", "id", "organisation_id"),
                ResourceKind.CLOSE_REQUEST to
                    Locator("fiscal_period_close_request", "id", "organisation_id"),
                ResourceKind.POSTING_RULE to Locator("posting_rule", "id", "organisation_id"),
                ResourceKind.POSTING_RULE_WITHOUT_VERSION to
                    Locator("posting_rule", "id", "organisation_id"),
                ResourceKind.POSTING_RULE_VERSION to
                    Locator("posting_rule_version", "id", "organisation_id"),
                ResourceKind.MANUAL_JOURNAL to Locator("manual_journal", "id", "organisation_id"),
                ResourceKind.JOURNAL to Locator("journal_entry", "id", "organisation_id"),
                ResourceKind.RECONCILIATION_RUN to
                    Locator("control_account_reconciliation_run", "id", "organisation_id"),
                ResourceKind.EXCHANGE_RATE to Locator("exchange_rate", "id", "organisation_id"),
                ResourceKind.EXCHANGE_RATE_TOLERANCE to
                    Locator("exchange_rate_tolerance", "id", "organisation_id"),
                ResourceKind.BALANCE_WATCH_THRESHOLD to
                    Locator("balance_watch_threshold", "id", "organisation_id"),
                ResourceKind.FX_REVALUATION_RUN to
                    Locator("fx_revaluation_run", "id", "organisation_id"),
                ResourceKind.SURPLUS_APPROPRIATION to
                    Locator("surplus_appropriation", "id", "organisation_id"),
                ResourceKind.OPENING_BATCH to
                    Locator("opening_balance_batch", "id", "organisation_id"),
                ResourceKind.CHART_TEMPLATE_ADOPTION to
                    Locator("chart_template_adoption", "id", "organisation_id"),
                ResourceKind.ACCOUNT_MAPPING_SET to
                    Locator("gl_account_mapping_set", "id", "organisation_id"),
                ResourceKind.APPROVED_ACCOUNT_MAPPING_SET to
                    Locator("gl_account_mapping_set", "id", "organisation_id"),
                ResourceKind.SUBMITTABLE_POSTING_RULE_VERSION to
                    Locator("posting_rule_version", "id", "organisation_id"),
            )
    }
}

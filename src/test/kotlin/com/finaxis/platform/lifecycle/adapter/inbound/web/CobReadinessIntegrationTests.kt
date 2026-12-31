package com.finaxis.platform.lifecycle.adapter.inbound.web

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipal
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.CONTROL_ACCOUNT_RECONCILIATION_RUN
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.hasItem
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MockMvcResultMatchersDsl
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Full-stack proof of the close-of-business readiness read (#168): `GET
 * /api/v1/tenant/business-date/cob/readiness` reports BLOCKING and ADVISORY checks over the
 * lifecycle row state and the accounting snapshot, gated by `cob.start` (with the
 * `business_date.view` the catalogue pairs with it), and changes nothing. Since #582 `cob/start`
 * and a move of the date ask the same checks and refuse while a BLOCKING one fails; how an override
 * lets them through is `EndOfDayOverrideApiIntegrationTests`.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
@Suppress("TooManyFunctions")
class CobReadinessIntegrationTests
    @Autowired
    constructor(
        private val mockMvc: MockMvc,
        private val dsl: DSLContext,
        organisationProvisioningService: OrganisationProvisioningService,
    ) {
        private val fixture = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
        private val journalFixture = JournalSchemaFixture(dsl)
        private val admin = seedUser("admin")

        @Test
        fun `a tenant with no accounting data is ready with every check passing`() {
            val organisationId = fixture.createActiveOrganisation("cob-clean", admin)

            readiness(organisationId, admin).andExpect {
                status { isOk() }
                jsonPath("$.ready") { value(true) }
                jsonPath("$.status") { value("OPEN") }
                jsonPath("$.business_date") { exists() }
                jsonPath("$.checks.length()") { value(CHECK_CODES.size) }
                CHECK_CODES.forEach { code -> checkStatus(code, "PASS") }
                // No fiscal calendar: the next-period check does not apply, and says so.
                jsonPath("$.checks[?(@.code=='next_business_date_period_open')].detail") {
                    value(hasItem(containsString("not in use")))
                }
                // Severity is fixed per check, and a passing check carries no count.
                jsonPath("$.checks[?(@.code=='business_date_open')].severity") {
                    value("BLOCKING")
                }
                jsonPath("$.checks[?(@.code=='organisation_active')].severity") {
                    value("BLOCKING")
                }
                jsonPath("$.checks[?(@.code=='manual_journals_pending_approval')].severity") {
                    value("BLOCKING")
                }
                jsonPath("$.checks[?(@.code=='manual_journals_draft')].severity") {
                    value("ADVISORY")
                }
                jsonPath("$.checks[?(@.code=='reconciliation_breaks')].severity") {
                    value("ADVISORY")
                }
                jsonPath("$.checks[?(@.code=='reconciliation_tolerance_matches')].severity") {
                    value("ADVISORY")
                }
            }
        }

        @Test
        fun `a tenant with a calendar but no open period for the next date is not ready`() {
            // COA-14: the day after the business date is what the next advance arrives at. Nothing
            // predicted an outage there before; a calendar that stops short of it, a provisioned
            // period and a closed one each fail the one check. A tenant with no calendar at all is
            // not in this test: its calendar is not in use, and the check does not apply to it.
            val gap =
                fixture.createActiveOrganisation("cob-gap", admin).also {
                    period(it, "OPEN", daysAfterToday = 0)
                }
            val future =
                fixture.createActiveOrganisation("cob-future", admin).also { period(it, "FUTURE") }
            val closed =
                fixture.createActiveOrganisation("cob-closed-period", admin).also {
                    period(it, "CLOSED")
                }

            listOf(gap, future, closed).forEach { organisationId ->
                readiness(organisationId, admin).andExpect {
                    status { isOk() }
                    jsonPath("$.ready") { value(false) }
                    checkStatus("next_business_date_period_open", "FAIL")
                    jsonPath("$.checks[?(@.code=='next_business_date_period_open')].severity") {
                        value("BLOCKING")
                    }
                    // Nothing else is wrong with these tenants.
                    checkStatus("business_date_open", "PASS")
                    checkStatus("manual_journals_pending_approval", "PASS")
                }
            }
        }

        @Test
        fun `a tenant is protected once its calendar exists and ready once it covers the date`() {
            val organisationId = fixture.createActiveOrganisation("cob-adopts", admin)
            readiness(organisationId, admin).andExpect {
                jsonPath("$.ready") { value(true) }
                checkStatus("next_business_date_period_open", "PASS")
            }

            period(organisationId, "OPEN", daysAfterToday = 0)
            readiness(organisationId, admin).andExpect {
                jsonPath("$.ready") { value(false) }
                checkStatus("next_business_date_period_open", "FAIL")
            }

            dsl
                .update(ACCOUNTING_FISCAL_PERIOD)
                .set(
                    ACCOUNTING_FISCAL_PERIOD.END_DATE,
                    ACCOUNTING_FISCAL_PERIOD.END_DATE.plus(FORTNIGHT.toInt()),
                ).where(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID.eq(organisationId))
                .execute()
            readiness(organisationId, admin).andExpect {
                jsonPath("$.ready") { value(true) }
                checkStatus("next_business_date_period_open", "PASS")
                jsonPath("$.checks[?(@.code=='next_business_date_period_open')].detail") {
                    value(hasItem(containsString("is OPEN")))
                }
            }
        }

        @Test
        fun `a year due to close warns until a retained-earnings account is active`() {
            // ADR 0059 decision 5: the year ends within 60 days and its final period is not
            // closed, so the close would be refused without the account. Advice only.
            val organisationId = fixture.createActiveOrganisation("cob-retained", admin)
            period(organisationId, "OPEN")

            readiness(organisationId, admin).andExpect {
                jsonPath("$.ready") { value(true) }
                checkStatus("retained_earnings_account_designated", "WARN")
                jsonPath("$.checks[?(@.code=='retained_earnings_account_designated')].severity") {
                    value("ADVISORY")
                }
            }

            val accountId = insertRetainedEarnings(organisationId, "ACTIVE")
            readiness(organisationId, admin).andExpect {
                checkStatus("retained_earnings_account_designated", "PASS")
            }

            dsl
                .update(GL_ACCOUNT)
                .set(GL_ACCOUNT.STATUS, "INACTIVE")
                .where(GL_ACCOUNT.ID.eq(accountId))
                .execute()
            readiness(organisationId, admin).andExpect {
                checkStatus("retained_earnings_account_designated", "WARN")
            }
        }

        @Test
        fun `a year that is not yet due or already closed needs no retained-earnings account`() {
            val distant =
                fixture.createActiveOrganisation("cob-retained-far", admin).also {
                    period(it, "OPEN", daysAfterToday = DISTANT, yearEndDaysAfterToday = DISTANT)
                }
            val closed =
                fixture.createActiveOrganisation("cob-retained-closed", admin).also {
                    period(it, "CLOSED")
                }

            listOf(distant, closed).forEach { organisationId ->
                readiness(organisationId, admin).andExpect {
                    checkStatus("retained_earnings_account_designated", "PASS")
                }
            }
        }

        @Test
        fun `a pending approval manual journal blocks and carries its count`() {
            val organisationId = fixture.createActiveOrganisation("cob-pending", admin)
            insertManualJournal(organisationId, "PENDING_APPROVAL")
            insertManualJournal(organisationId, "PENDING_APPROVAL")
            insertManualJournal(organisationId, "CANCELLED")

            readiness(organisationId, admin).andExpect {
                status { isOk() }
                jsonPath("$.ready") { value(false) }
                checkStatus("manual_journals_pending_approval", "FAIL")
                jsonPath("$.checks[?(@.code=='manual_journals_pending_approval')].count") {
                    value(2)
                }
                checkStatus("manual_journals_draft", "PASS")
                checkStatus("reconciliation_breaks", "PASS")
                checkStatus("business_date_open", "PASS")
            }
        }

        @Test
        fun `a draft manual journal only warns and the tenant stays ready`() {
            val organisationId = fixture.createActiveOrganisation("cob-draft", admin)
            insertManualJournal(organisationId, "DRAFT")

            readiness(organisationId, admin).andExpect {
                status { isOk() }
                jsonPath("$.ready") { value(true) }
                checkStatus("manual_journals_draft", "WARN")
                jsonPath("$.checks[?(@.code=='manual_journals_draft')].count") { value(1) }
                checkStatus("manual_journals_pending_approval", "PASS")
            }
        }

        @Test
        fun `only the latest run per control account counts as a break`() {
            val organisationId = fixture.createActiveOrganisation("cob-breaks", admin)
            // A tenant with a chart needs a calendar to be ready (#437).
            period(organisationId, "OPEN")
            val superseded =
                journalFixture.insertControlAccount(
                    organisationId,
                    "2100",
                    "LIABILITY",
                    ControlSubledgerKind.SAVINGS_DEPOSITS,
                )
            val stillBroken =
                journalFixture.insertControlAccount(
                    organisationId,
                    "2200",
                    "LIABILITY",
                    ControlSubledgerKind.SHARE_CAPITAL,
                )
            // 2100: BREAK on the 1st, MATCHED on the 2nd. The old BREAK is superseded.
            insertRun(organisationId, superseded, LocalDate.of(2026, 8, 1), "BREAK")
            insertRun(organisationId, superseded, LocalDate.of(2026, 8, 2), "MATCHED")
            // 2200: MATCHED on the 1st, BREAK on the 2nd. The newest run is the break.
            insertRun(organisationId, stillBroken, LocalDate.of(2026, 8, 1), "MATCHED")
            insertRun(organisationId, stillBroken, LocalDate.of(2026, 8, 2), "BREAK")

            readiness(organisationId, admin).andExpect {
                status { isOk() }
                jsonPath("$.ready") { value(true) }
                checkStatus("reconciliation_breaks", "WARN")
                jsonPath("$.checks[?(@.code=='reconciliation_breaks')].count") { value(1) }
            }
        }

        @Test
        fun `a tenant with an approved chart of accounts but no calendar is not ready`() {
            // #437: it has an ACTIVE account, so the missing calendar blocks like any gap.
            val organisationId = fixture.createActiveOrganisation("cob-chart-only", admin)
            journalFixture.insertAccount(organisationId, "1000", "ASSET")

            readiness(organisationId, admin).andExpect {
                status { isOk() }
                jsonPath("$.ready") { value(false) }
                checkStatus("next_business_date_period_open", "FAIL")
            }
        }

        @Test
        fun `a superseded break alone leaves the check passing`() {
            val organisationId = fixture.createActiveOrganisation("cob-superseded", admin)
            period(organisationId, "OPEN")
            val account =
                journalFixture.insertControlAccount(
                    organisationId,
                    "2100",
                    "LIABILITY",
                    ControlSubledgerKind.SAVINGS_DEPOSITS,
                )
            insertRun(organisationId, account, LocalDate.of(2026, 8, 1), "BREAK")
            insertRun(organisationId, account, LocalDate.of(2026, 8, 2), "MATCHED")

            readiness(organisationId, admin).andExpect {
                status { isOk() }
                checkStatus("reconciliation_breaks", "PASS")
            }
        }

        @Test
        fun `another tenant's pending journals and breaks are never counted`() {
            val organisationId = fixture.createActiveOrganisation("cob-mine", admin)
            val other = fixture.createActiveOrganisation("cob-other", seedUser("other-admin"))
            insertManualJournal(other, "PENDING_APPROVAL")
            insertManualJournal(other, "DRAFT")

            readiness(organisationId, admin).andExpect {
                status { isOk() }
                jsonPath("$.ready") { value(true) }
                checkStatus("manual_journals_pending_approval", "PASS")
                checkStatus("manual_journals_draft", "PASS")
            }
        }

        @Test
        fun `a business date that is not open blocks`() {
            val organisationId = fixture.createActiveOrganisation("cob-closing", admin)
            post(
                "${ApiPaths.BUSINESS_DATE}/cob/start",
                token(admin, organisationId, "cob.start"),
            ).andExpect { status { isOk() } }

            readiness(organisationId, admin).andExpect {
                status { isOk() }
                jsonPath("$.ready") { value(false) }
                jsonPath("$.status") { value("CLOSING") }
                checkStatus("business_date_open", "FAIL")
                checkStatus("organisation_active", "PASS")
            }
        }

        @Test
        fun `a caller without cob start is refused by name and a holder with its views reads`() {
            val organisationId = fixture.createActiveOrganisation("cob-perm", admin)
            val viewOnly = seedUser("view-only")
            fixture.grantTenantPermissionsExactly(organisationId, viewOnly, "business_date.view")
            val noView = seedUser("start-only")
            fixture.grantTenantPermissionsExactly(organisationId, noView, "cob.start")
            val holder = seedUser("holder")
            fixture.grantTenantPermissionsWithViews(organisationId, holder, "cob.start")

            // The token carries the coarse authority, so the service check names the missing code.
            readiness(organisationId, viewOnly).andExpect { forbiddenNaming("cob.start") }
            readiness(organisationId, noView).andExpect { forbiddenNaming("business_date.view") }
            readiness(organisationId, holder).andExpect {
                status { isOk() }
                jsonPath("$.ready") { value(true) }
            }
        }

        @Test
        fun `cob starts once nothing waits for an approval and then completes`() {
            val organisationId = fixture.createActiveOrganisation("cob-advisory", admin)
            insertManualJournal(organisationId, "PENDING_APPROVAL")
            readiness(organisationId, admin).andExpect { jsonPath("$.ready") { value(false) } }

            post("${ApiPaths.BUSINESS_DATE}/cob/start", token(admin, organisationId, "cob.start"))
                .andExpect {
                    status { isConflict() }
                    jsonPath("$.code") { value("lifecycle.end_of_day_blocked") }
                    jsonPath("$.detail") {
                        value(containsString("manual_journals_pending_approval"))
                    }
                }
            // Rejected: a draft again, which only warns.
            dsl
                .update(MANUAL_JOURNAL)
                .set(MANUAL_JOURNAL.STATUS, "DRAFT")
                .where(MANUAL_JOURNAL.ORGANISATION_ID.eq(organisationId))
                .execute()

            post("${ApiPaths.BUSINESS_DATE}/cob/start", token(admin, organisationId, "cob.start"))
                .andExpect {
                    status { isOk() }
                    jsonPath("$.status") { value("CLOSING") }
                }
            post(
                "${ApiPaths.BUSINESS_DATE}/cob/complete",
                token(admin, organisationId, "cob.complete"),
            ).andExpect {
                status { isOk() }
                jsonPath("$.status") { value("CLOSED") }
            }
        }

        private fun MockMvcResultMatchersDsl.checkStatus(
            code: String,
            status: String,
        ) {
            jsonPath("$.checks[?(@.code=='$code')].status") { value(status) }
        }

        private fun MockMvcResultMatchersDsl.forbiddenNaming(code: String) {
            status { isForbidden() }
            content { contentTypeCompatibleWith("application/problem+json") }
            jsonPath("$.code") { value("forbidden") }
            jsonPath("$.detail") { value("Missing permission: $code.") }
        }

        private fun readiness(
            organisationId: UUID,
            actor: UUID,
        ): ResultActionsDsl =
            mockMvc.get("${ApiPaths.BUSINESS_DATE}/cob/readiness") {
                with(authentication(token(actor, organisationId, "cob.start")))
            }

        private fun post(
            path: String,
            token: AppPrincipalAuthenticationToken,
        ): ResultActionsDsl =
            mockMvc.post(path) {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content = "{}"
                with(authentication(token))
            }

        /**
         * The tenant's only period, from the business date to [daysAfterToday] days after it: the
         * default covers the next business date, `0` ends the period on the business date itself.
         */
        private fun period(
            organisationId: UUID,
            status: String,
            daysAfterToday: Long = FORTNIGHT,
            yearEndDaysAfterToday: Long = FORTNIGHT,
        ) {
            val today =
                requireNotNull(
                    dsl
                        .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
                        .from(BUSINESS_DATE)
                        .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
                        .fetchOne(BUSINESS_DATE.CURRENT_BUSINESS_DATE),
                )
            val now = OffsetDateTime.now()
            val yearId =
                dsl
                    .insertInto(ACCOUNTING_FISCAL_YEAR)
                    .set(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID, organisationId)
                    .set(ACCOUNTING_FISCAL_YEAR.YEAR_CODE, "FY-COB")
                    .set(ACCOUNTING_FISCAL_YEAR.YEAR_NAME, "Readiness year")
                    .set(ACCOUNTING_FISCAL_YEAR.START_DATE, today)
                    .set(ACCOUNTING_FISCAL_YEAR.END_DATE, today.plusDays(yearEndDaysAfterToday))
                    .set(ACCOUNTING_FISCAL_YEAR.CREATED_AT, now)
                    .set(ACCOUNTING_FISCAL_YEAR.UPDATED_AT, now)
                    .returning(ACCOUNTING_FISCAL_YEAR.ID)
                    .fetchOne()!!
                    .id!!
            dsl
                .insertInto(ACCOUNTING_FISCAL_PERIOD)
                .set(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID, organisationId)
                .set(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID, yearId)
                .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER, 1)
                .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NAME, "Readiness period")
                .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, today)
                .set(ACCOUNTING_FISCAL_PERIOD.END_DATE, today.plusDays(daysAfterToday))
                .set(ACCOUNTING_FISCAL_PERIOD.STATUS, status)
                .set(ACCOUNTING_FISCAL_PERIOD.CREATED_AT, now)
                .set(ACCOUNTING_FISCAL_PERIOD.UPDATED_AT, now)
                .execute()
        }

        private fun insertRetainedEarnings(
            organisationId: UUID,
            status: String,
        ): UUID {
            val now = OffsetDateTime.now()
            return dsl
                .insertInto(GL_ACCOUNT)
                .set(GL_ACCOUNT.ORGANISATION_ID, organisationId)
                .set(GL_ACCOUNT.ACCOUNT_CODE, "3100")
                .set(GL_ACCOUNT.ACCOUNT_NAME, "Retained earnings")
                .set(GL_ACCOUNT.ACCOUNT_CLASS, "EQUITY")
                .set(GL_ACCOUNT.ACCOUNT_USAGE, "POSTABLE")
                .set(GL_ACCOUNT.MANUAL_POSTING_ALLOWED, true)
                .set(GL_ACCOUNT.CURRENCY_CODE, "KES")
                .set(GL_ACCOUNT.IS_MONETARY, false)
                .set(GL_ACCOUNT.DESIGNATION, "RETAINED_EARNINGS")
                .set(GL_ACCOUNT.STATUS, status)
                .set(GL_ACCOUNT.CREATED_AT, now)
                .set(GL_ACCOUNT.UPDATED_AT, now)
                .returning(GL_ACCOUNT.ID)
                .fetchOne()!!
                .id!!
        }

        private fun insertManualJournal(
            organisationId: UUID,
            status: String,
        ) {
            val now = OffsetDateTime.now()
            dsl
                .insertInto(MANUAL_JOURNAL)
                .set(MANUAL_JOURNAL.ORGANISATION_ID, organisationId)
                .set(MANUAL_JOURNAL.TITLE, "Adjustment")
                .set(MANUAL_JOURNAL.NARRATIVE, "Readiness test")
                .set(MANUAL_JOURNAL.STATUS, status)
                .set(MANUAL_JOURNAL.CREATED_AT, now)
                .set(MANUAL_JOURNAL.UPDATED_AT, now)
                .execute()
        }

        private fun insertRun(
            organisationId: UUID,
            accountId: UUID,
            asOf: LocalDate,
            status: String,
        ) {
            val broken = status == "BREAK"
            val now = OffsetDateTime.now()
            dsl
                .insertInto(CONTROL_ACCOUNT_RECONCILIATION_RUN)
                .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.ORGANISATION_ID, organisationId)
                .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.GL_ACCOUNT_ID, accountId)
                .set(
                    CONTROL_ACCOUNT_RECONCILIATION_RUN.CONTROL_SUBLEDGER_KIND,
                    kindOf(accountId),
                ).set(CONTROL_ACCOUNT_RECONCILIATION_RUN.AS_OF_DATE, asOf)
                .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.CURRENCY_CODE, "KES")
                .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.GL_BALANCE, BigDecimal("-100"))
                .set(
                    CONTROL_ACCOUNT_RECONCILIATION_RUN.SUBLEDGER_BALANCE,
                    BigDecimal(if (broken) "-90" else "-100"),
                ).set(CONTROL_ACCOUNT_RECONCILIATION_RUN.STATUS, status)
                .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.PROVIDER, "test")
                .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.CREATED_AT, now)
                .set(CONTROL_ACCOUNT_RECONCILIATION_RUN.UPDATED_AT, now)
                .execute()
        }

        private fun kindOf(accountId: UUID): String =
            dsl
                .fetchOne("SELECT control_subledger_kind FROM gl_account WHERE id = ?", accountId)!!
                .get(0, String::class.java)

        private fun token(
            userId: UUID,
            organisationId: UUID,
            permission: String,
        ) = AppPrincipalAuthenticationToken(
            AppPrincipal(
                userId = userId,
                keycloakSubject = "user-$userId",
                organisationId = organisationId,
                membershipId = uuidV7(),
                branchId = null,
                email = "user@cob-readiness.test",
                fullName = "Cob Readiness User",
                permissions = setOf(permission),
            ),
        )

        private fun seedUser(label: String): UUID {
            val id = uuidV7()
            val now = OffsetDateTime.now()
            dsl
                .insertInto(USER_ACCOUNT)
                .set(USER_ACCOUNT.ID, id)
                .set(USER_ACCOUNT.USERNAME, "$label-$id")
                .set(USER_ACCOUNT.EMAIL, "$label-$id@cob-readiness.test")
                .set(USER_ACCOUNT.DISPLAY_NAME, label)
                .set(USER_ACCOUNT.STATUS, "ACTIVE")
                .set(USER_ACCOUNT.CREATED_AT, now)
                .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
                .set(USER_ACCOUNT.UPDATED_AT, now)
                .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
                .execute()
            return id
        }

        private companion object {
            const val FORTNIGHT = 14L
            const val DISTANT = 200L

            val CHECK_CODES =
                listOf(
                    "business_date_open",
                    "organisation_active",
                    "manual_journals_pending_approval",
                    "manual_journals_draft",
                    "reconciliation_breaks",
                    "reconciliation_tolerance_matches",
                    "next_business_date_period_open",
                    "retained_earnings_account_designated",
                    "tills_closed",
                    "vaults_closed",
                    "till_variances_decided",
                    "till_cash_returned",
                    "cash_transfers_decided",
                    "payout_batches_decided",
                    "checkoff_credited",
                    "statements_imported",
                    "suspense_resolved",
                    "reconciliation_resolved",
                    "receipts_cleared",
                    "floats_within_limits",
                    "savings_interest_paid",
                    "loan_interest_posted",
                )
        }
    }

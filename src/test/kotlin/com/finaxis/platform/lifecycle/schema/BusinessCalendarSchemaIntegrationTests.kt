package com.finaxis.platform.lifecycle.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertViolates
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.BUSINESS_CALENDAR_CLOSURE
import com.finaxis.platform.jooq.tables.references.MARKET_PUBLIC_HOLIDAY
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The two tables `V62` creates (#507, ADR 0060 Q7 and Q8; ERD "Column definitions for the #507
 * tables"): their CHECKs and unique indexes, the generated tenant-wide branch key, the foreign keys
 * and the application role's privileges.
 *
 * Every row is written through the application's connection, so the privilege assertions exercise
 * the role production runs as. Holidays are global: this class owns the market `GH` in 2095 and
 * nothing else in the suite uses it. Each closure test gets a fresh tenant, and closure dates are
 * distinct per row, so the classes sharing this database do not see each other's rows.
 *
 * Each refusal asserts the constraint it names, and each shape is built so that exactly one CHECK
 * can fire, so the name in the failure is the one under test. The legal shapes, and the
 * application role's approval, cancellation, locking and rename of rows, are in the same class.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class BusinessCalendarSchemaIntegrationTests(
    dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) : BusinessCalendarRowsSupport(dsl) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

    @Test
    fun `a second active holiday on the same market and date is refused, a cancelled one is not`() {
        val first = insertHoliday(date = HOLIDAY_DAY)
        assertViolates("uq_market_public_holiday_date") {
            insertHoliday(date = HOLIDAY_DAY)
        }
        dsl
            .update(MARKET_PUBLIC_HOLIDAY)
            .set(MARKET_PUBLIC_HOLIDAY.STATUS, "CANCELLED")
            .where(MARKET_PUBLIC_HOLIDAY.ID.eq(first))
            .execute()
        insertHoliday(date = HOLIDAY_DAY)
    }

    @Test
    fun `holiday market, name and status are checked`() {
        val day = nextHolidayDay()
        assertViolates("chk_market_public_holiday_market") {
            insertHoliday(market = "gh", date = day)
        }
        assertViolates("chk_market_public_holiday_name") {
            insertHoliday(date = day) { name = "" }
        }
        assertViolates("chk_market_public_holiday_name") {
            insertHoliday(date = day) { name = "n".repeat(201) }
        }
        assertViolates("chk_market_public_holiday_status") {
            insertHoliday(date = day) { status = "DELETED" }
        }
    }

    @Test
    fun `a holiday name that is only whitespace is refused`() {
        assertViolates("chk_market_public_holiday_name") {
            insertHoliday(date = nextHolidayDay()) { name = " " }
        }
    }

    @Test
    fun `a holiday citation is checked for length and for whitespace`() {
        assertViolates("chk_market_public_holiday_citation") {
            insertHoliday(date = nextHolidayDay()) { citation = " " }
        }
        assertViolates("chk_market_public_holiday_citation") {
            insertHoliday(date = nextHolidayDay()) { citation = "" }
        }
        assertViolates("chk_market_public_holiday_citation") {
            insertHoliday(date = nextHolidayDay()) { citation = "c".repeat(501) }
        }
    }

    @Test
    fun `a holiday row version may not be negative`() {
        assertViolates("chk_market_public_holiday_version") {
            insertHoliday(date = nextHolidayDay()) { rowVersion = -1 }
        }
    }

    @Test
    fun `the tenant-wide closure has the all-zero branch key and a nil branch id is refused`() {
        val org = tenants.createActiveOrganisation("cal-key", tenants.createPlatformOperator())
        val closure = insertClosure(ClosureRow(org))
        val key = keyOf(closure)
        assertEquals(NIL, key, "a tenant-wide closure keys on the all-zero UUID")
        assertViolates("chk_business_calendar_closure_branch_not_nil") {
            insertClosure(ClosureRow(org, branch = NIL))
        }
    }

    @Test
    fun `one pending and one approved closure per scope and date`() {
        val org = tenants.createActiveOrganisation("cal-unique", tenants.createPlatformOperator())
        val branch = headOffice(org)
        val day = nextDate()
        insertClosure(ClosureRow(org, date = day))
        assertViolates("uq_business_calendar_closure_pending") {
            insertClosure(ClosureRow(org, date = day))
        }
        insertClosure(ClosureRow(org, branch = branch, date = day)) // a branch is its own scope

        val approvedDay = nextDate()
        insertClosure(approvedRow(org, approvedDay))
        assertViolates("uq_business_calendar_closure_approved") {
            insertClosure(approvedRow(org, approvedDay))
        }
    }

    @Test
    fun `an approved closure is decided by someone other than its proposer`() {
        val org = tenants.createActiveOrganisation("cal-second", tenants.createPlatformOperator())
        val proposer = uuidV7()
        assertViolates("chk_business_calendar_closure_second_actor") {
            insertClosure(
                ClosureRow(
                    org,
                    status = "APPROVED",
                    proposedBy = proposer,
                    acts = Acts(decidedBy = proposer),
                ),
            )
        }
    }

    @Test
    fun `an approved closure must name its decider`() {
        val org = tenants.createActiveOrganisation("cal-decider", tenants.createPlatformOperator())
        assertViolates("chk_business_calendar_closure_decision") {
            insertClosure(ClosureRow(org, status = "APPROVED"))
        }
    }

    @Test
    fun `a pending closure may not carry a decision`() {
        val org = tenants.createActiveOrganisation("cal-pending", tenants.createPlatformOperator())
        assertViolates("chk_business_calendar_closure_decision") {
            insertClosure(ClosureRow(org, acts = Acts(decidedAt = now())))
        }
    }

    @Test
    fun `a withdrawal is made by the proposer`() {
        val org = tenants.createActiveOrganisation("cal-withdraw", tenants.createPlatformOperator())
        assertViolates("chk_business_calendar_closure_withdrawn_by_proposer") {
            insertClosure(
                ClosureRow(
                    org,
                    status = "WITHDRAWN",
                    acts = Acts(decidedBy = uuidV7()),
                ),
            )
        }
    }

    @Test
    fun `a rejection carries a decision reason of 1 to 500 characters that is not blank`() {
        val org = tenants.createActiveOrganisation("cal-reject", tenants.createPlatformOperator())
        assertViolates("chk_business_calendar_closure_decision_reason") {
            insertClosure(rejectedRow(org, decisionReason = null))
        }
        assertViolates("chk_business_calendar_closure_decision_reason") {
            insertClosure(rejectedRow(org, decisionReason = " "))
        }
        assertViolates("chk_business_calendar_closure_decision_reason") {
            insertClosure(rejectedRow(org, decisionReason = "d".repeat(501)))
        }
    }

    @Test
    fun `only a rejection carries a decision reason`() {
        val org =
            tenants.createActiveOrganisation("cal-only-reject", tenants.createPlatformOperator())
        assertViolates("chk_business_calendar_closure_decision_reason") {
            insertClosure(
                ClosureRow(
                    org,
                    status = "APPROVED",
                    acts = Acts(decidedBy = uuidV7(), decisionReason = "approved"),
                ),
            )
        }
    }

    @Test
    fun `a cancellation is made by someone other than the proposer`() {
        val org = tenants.createActiveOrganisation("cal-cancel", tenants.createPlatformOperator())
        val proposer = uuidV7()
        val approver = uuidV7()
        assertViolates("chk_business_calendar_closure_cancelled_by_other") {
            insertClosure(
                ClosureRow(
                    org,
                    status = "CANCELLED",
                    proposedBy = proposer,
                    acts =
                        Acts(
                            decidedBy = approver,
                            cancelledBy = proposer,
                            cancellationReason = "withdrawn by the proposer",
                        ),
                ),
            )
        }
    }

    @Test
    fun `a cancellation carries a reason of 1 to 500 characters that is not blank`() {
        val org = tenants.createActiveOrganisation("cal-cancel-r", tenants.createPlatformOperator())
        assertViolates("chk_business_calendar_closure_cancellation") {
            insertClosure(cancelledRow(org, cancellationReason = " "))
        }
        assertViolates("chk_business_calendar_closure_cancellation") {
            insertClosure(cancelledRow(org, cancellationReason = "c".repeat(501)))
        }
    }

    @Test
    fun `a cancellation stamp belongs to a cancelled closure`() {
        val org = tenants.createActiveOrganisation("cal-cancel-s", tenants.createPlatformOperator())
        val approver = uuidV7()
        assertViolates("chk_business_calendar_closure_cancellation") {
            insertClosure(
                ClosureRow(
                    org,
                    status = "APPROVED",
                    acts = Acts(decidedBy = approver, cancelledAt = now()),
                ),
            )
        }
    }

    @Test
    fun `a closure status is one of the five states`() {
        val org = tenants.createActiveOrganisation("cal-status", tenants.createPlatformOperator())
        assertViolates("chk_business_calendar_closure_status") {
            insertClosure(ClosureRow(org, status = "DELETED", acts = Acts(decidedBy = uuidV7())))
        }
    }

    @Test
    fun `a closure reason is 1 to 500 characters that is not blank`() {
        val org = tenants.createActiveOrganisation("cal-reason", tenants.createPlatformOperator())
        assertViolates("chk_business_calendar_closure_reason") {
            insertClosure(ClosureRow(org).apply { reason = " " })
        }
        assertViolates("chk_business_calendar_closure_reason") {
            insertClosure(ClosureRow(org).apply { reason = "r".repeat(501) })
        }
    }

    @Test
    fun `a closure row version may not be negative`() {
        val org = tenants.createActiveOrganisation("cal-version", tenants.createPlatformOperator())
        assertViolates("chk_business_calendar_closure_version") {
            insertClosure(ClosureRow(org).apply { rowVersion = -1 })
        }
    }

    @Test
    fun `a closure names an organisation that exists`() {
        assertViolates("fk_business_calendar_closure_organisation") {
            insertClosure(ClosureRow(uuidV7()))
        }
    }

    @Test
    fun `a closure names a branch of its own organisation`() {
        val home = tenants.createActiveOrganisation("cal-home", tenants.createPlatformOperator())
        val other = tenants.createActiveOrganisation("cal-away", tenants.createPlatformOperator())
        assertViolates("fk_business_calendar_closure_branch") {
            insertClosure(ClosureRow(home, branch = headOffice(other)))
        }
    }

    @Test
    fun `the application role cannot rewrite a closure's proposal and cannot delete it`() {
        val org = tenants.createActiveOrganisation("cal-priv", tenants.createPlatformOperator())
        val closure = insertClosure(ClosureRow(org))

        assertPrivilegeRefused("UPDATE business_calendar_closure.closure_date") {
            dsl
                .update(BUSINESS_CALENDAR_CLOSURE)
                .set(BUSINESS_CALENDAR_CLOSURE.CLOSURE_DATE, nextDate())
                .where(BUSINESS_CALENDAR_CLOSURE.ID.eq(closure))
                .execute()
        }
        assertPrivilegeRefused("UPDATE business_calendar_closure.reason") {
            dsl
                .update(BUSINESS_CALENDAR_CLOSURE)
                .set(BUSINESS_CALENDAR_CLOSURE.REASON, "rewritten")
                .where(BUSINESS_CALENDAR_CLOSURE.ID.eq(closure))
                .execute()
        }
        assertPrivilegeRefused("UPDATE business_calendar_closure.proposed_by") {
            dsl
                .update(BUSINESS_CALENDAR_CLOSURE)
                .set(BUSINESS_CALENDAR_CLOSURE.PROPOSED_BY, uuidV7())
                .where(BUSINESS_CALENDAR_CLOSURE.ID.eq(closure))
                .execute()
        }
        assertPrivilegeRefused("DELETE business_calendar_closure") {
            dsl
                .deleteFrom(BUSINESS_CALENDAR_CLOSURE)
                .where(BUSINESS_CALENDAR_CLOSURE.ID.eq(closure))
                .execute()
        }
    }

    @Test
    fun `the application role cannot rewrite a holiday's date, market or citation, or delete it`() {
        val holiday = insertHoliday(date = nextHolidayDay())

        assertPrivilegeRefused("UPDATE market_public_holiday.holiday_date") {
            dsl
                .update(MARKET_PUBLIC_HOLIDAY)
                .set(MARKET_PUBLIC_HOLIDAY.HOLIDAY_DATE, HOLIDAY_DAY.plusYears(1))
                .where(MARKET_PUBLIC_HOLIDAY.ID.eq(holiday))
                .execute()
        }
        assertPrivilegeRefused("UPDATE market_public_holiday.market_code") {
            dsl
                .update(MARKET_PUBLIC_HOLIDAY)
                .set(MARKET_PUBLIC_HOLIDAY.MARKET_CODE, "UG")
                .where(MARKET_PUBLIC_HOLIDAY.ID.eq(holiday))
                .execute()
        }
        assertPrivilegeRefused("UPDATE market_public_holiday.source_citation") {
            dsl
                .update(MARKET_PUBLIC_HOLIDAY)
                .set(MARKET_PUBLIC_HOLIDAY.SOURCE_CITATION, "rewritten")
                .where(MARKET_PUBLIC_HOLIDAY.ID.eq(holiday))
                .execute()
        }
        assertPrivilegeRefused("DELETE market_public_holiday") {
            dsl
                .deleteFrom(MARKET_PUBLIC_HOLIDAY)
                .where(MARKET_PUBLIC_HOLIDAY.ID.eq(holiday))
                .execute()
        }
    }

    @Test
    fun `a rejected closure with a reason by another person is accepted`() {
        val org = tenants.createActiveOrganisation("cal-ok-rej", tenants.createPlatformOperator())
        val closure = insertClosure(rejectedRow(org, decisionReason = "Not in the gazette"))
        assertEquals("REJECTED", statusOf(closure))
    }

    @Test
    fun `a withdrawn closure decided by its proposer is accepted`() {
        val org = tenants.createActiveOrganisation("cal-ok-wd", tenants.createPlatformOperator())
        val proposer = uuidV7()
        val closure =
            insertClosure(
                ClosureRow(
                    org,
                    status = "WITHDRAWN",
                    proposedBy = proposer,
                    acts = Acts(decidedBy = proposer),
                ),
            )
        assertEquals("WITHDRAWN", statusOf(closure))
    }

    @Test
    fun `an approved closure cancelled by its approver with a reason is accepted`() {
        val org = tenants.createActiveOrganisation("cal-ok-can", tenants.createPlatformOperator())
        val closure = insertClosure(cancelledRow(org, "Market closure lifted"))
        assertEquals("CANCELLED", statusOf(closure))
    }

    @Test
    fun `the application role approves and cancels a closure and locks it for update`() {
        val org = tenants.createActiveOrganisation("cal-ok-upd", tenants.createPlatformOperator())
        val closure = insertClosure(ClosureRow(org))
        val approver = uuidV7()
        dsl
            .update(BUSINESS_CALENDAR_CLOSURE)
            .set(BUSINESS_CALENDAR_CLOSURE.STATUS, "APPROVED")
            .set(BUSINESS_CALENDAR_CLOSURE.DECIDED_BY, approver)
            .set(BUSINESS_CALENDAR_CLOSURE.DECIDED_AT, now())
            .set(BUSINESS_CALENDAR_CLOSURE.UPDATED_AT, now())
            .set(BUSINESS_CALENDAR_CLOSURE.ROW_VERSION, 1L)
            .where(BUSINESS_CALENDAR_CLOSURE.ID.eq(closure))
            .execute()
        assertEquals("APPROVED", statusOf(closure))
        assertEquals("APPROVED", lockedStatus(closure))

        dsl
            .update(BUSINESS_CALENDAR_CLOSURE)
            .set(BUSINESS_CALENDAR_CLOSURE.STATUS, "CANCELLED")
            .set(BUSINESS_CALENDAR_CLOSURE.CANCELLED_BY, approver)
            .set(BUSINESS_CALENDAR_CLOSURE.CANCELLED_AT, now())
            .set(BUSINESS_CALENDAR_CLOSURE.CANCELLATION_REASON, "Market closure lifted")
            .set(BUSINESS_CALENDAR_CLOSURE.ROW_VERSION, 2L)
            .where(BUSINESS_CALENDAR_CLOSURE.ID.eq(closure))
            .execute()
        assertEquals("CANCELLED", statusOf(closure))
    }

    @Test
    fun `the application role renames a holiday and bumps its version`() {
        val holiday = insertHoliday(date = nextHolidayDay())
        dsl
            .update(MARKET_PUBLIC_HOLIDAY)
            .set(MARKET_PUBLIC_HOLIDAY.NAME, "Renamed holiday")
            .set(MARKET_PUBLIC_HOLIDAY.UPDATED_AT, now())
            .set(MARKET_PUBLIC_HOLIDAY.UPDATED_BY, uuidV7())
            .set(MARKET_PUBLIC_HOLIDAY.ROW_VERSION, 1L)
            .where(MARKET_PUBLIC_HOLIDAY.ID.eq(holiday))
            .execute()
        assertEquals("Renamed holiday", nameOf(holiday))
    }
}

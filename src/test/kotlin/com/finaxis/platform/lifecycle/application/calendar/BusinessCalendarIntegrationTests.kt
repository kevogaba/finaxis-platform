package com.finaxis.platform.lifecycle.application.calendar

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.lifecycle.BusinessCalendar
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.TenantMarket
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.schema.BusinessCalendarRowsSupport
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The [BusinessCalendar] port over the real stores (#507, ADR 0060 D13): the profile, the market's
 * holidays and the approved closures, through the application role's connection.
 *
 * Holidays are global, so this class owns the markets `KE` and `TZ` in 2027, 2028 and 2031;
 * the window test uses tenant closures in 2030. Each holiday or closure date is its own within
 * the class.
 * Closures are per tenant and every test makes its own tenant, so no other test's rows are visible
 * to it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class BusinessCalendarIntegrationTests(
    dsl: DSLContext,
    private val calendar: BusinessCalendar,
    private val database: IsolatedPostgresDatabase,
) : BusinessCalendarRowsSupport(dsl) {
    @Autowired
    private lateinit var organisationProvisioningService: OrganisationProvisioningService

    private val tenants by lazy {
        TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    }

    @Test
    fun `holidays apply by the tenant's market and only while active`() {
        val kenya = tenant("KE")
        val tanzania = tenant("TZ")
        insertHoliday(market = "KE", date = LocalDate.of(2031, 12, 15))
        insertHoliday(market = "TZ", date = LocalDate.of(2031, 12, 16))
        insertHoliday(market = "KE", date = LocalDate.of(2031, 12, 17)) { status = "CANCELLED" }

        assertFalse(calendar.isBusinessDay(kenya, null, LocalDate.of(2031, 12, 15)))
        assertTrue(calendar.isBusinessDay(tanzania, null, LocalDate.of(2031, 12, 15)))
        assertFalse(calendar.isBusinessDay(tanzania, null, LocalDate.of(2031, 12, 16)))
        assertTrue(calendar.isBusinessDay(kenya, null, LocalDate.of(2031, 12, 16)))
        assertTrue(calendar.isBusinessDay(kenya, null, LocalDate.of(2031, 12, 17)))
    }

    @Test
    fun `a run of consecutive holidays is skipped in both directions`() {
        val kenya = tenant("KE")
        for (day in 22..24) {
            insertHoliday(market = "KE", date = LocalDate.of(2031, 12, day))
        }

        assertEquals(
            LocalDate.of(2031, 12, 25),
            calendar.nextBusinessDay(kenya, null, LocalDate.of(2031, 12, 21)),
        )
        assertEquals(
            LocalDate.of(2031, 12, 19),
            calendar.previousBusinessDay(kenya, null, LocalDate.of(2031, 12, 25)),
        )
    }

    @Test
    fun `a year end closes its tenant's days across the new year`() {
        val kenya = tenant("KE")
        insertHoliday(market = "KE", date = LocalDate.of(2028, 1, 3))
        for (day in 27..31) {
            insertClosure(approvedRow(kenya, LocalDate.of(2027, 12, day)))
        }

        assertFalse(calendar.isBusinessDay(kenya, null, LocalDate.of(2027, 12, 31)))
        assertFalse(calendar.isBusinessDay(kenya, null, LocalDate.of(2028, 1, 1)))
        assertFalse(calendar.isBusinessDay(kenya, null, LocalDate.of(2028, 1, 3)))
        assertTrue(calendar.isBusinessDay(kenya, null, LocalDate.of(2028, 1, 4)))
        assertEquals(
            LocalDate.of(2028, 1, 4),
            calendar.nextBusinessDay(kenya, null, LocalDate.of(2027, 12, 24)),
        )
        assertEquals(
            LocalDate.of(2027, 12, 24),
            calendar.previousBusinessDay(kenya, null, LocalDate.of(2028, 1, 4)),
        )
    }

    @Test
    fun `a branch closure closes only its branch and a tenant closure closes every branch`() {
        val kenya = tenant("KE")
        val head = headOffice(kenya)
        val second = secondBranch(kenya)
        insertClosure(approvedRow(kenya, LocalDate.of(2027, 12, 24)))
        insertClosure(approvedBranchRow(kenya, head, LocalDate.of(2027, 12, 29)))
        insertClosure(
            ClosureRow(
                kenya,
                branch = second,
                date = LocalDate.of(2027, 12, 30),
                status = "PENDING",
            ),
        )

        assertFalse(calendar.isBusinessDay(kenya, head, LocalDate.of(2027, 12, 24)))
        assertFalse(calendar.isBusinessDay(kenya, second, LocalDate.of(2027, 12, 24)))
        assertFalse(calendar.isBusinessDay(kenya, null, LocalDate.of(2027, 12, 24)))
        assertFalse(calendar.isBusinessDay(kenya, head, LocalDate.of(2027, 12, 29)))
        assertTrue(calendar.isBusinessDay(kenya, second, LocalDate.of(2027, 12, 29)))
        assertTrue(calendar.isBusinessDay(kenya, null, LocalDate.of(2027, 12, 29)))
        assertTrue(calendar.isBusinessDay(kenya, second, LocalDate.of(2027, 12, 30)))

        assertEquals(
            LocalDate.of(2027, 12, 30),
            calendar.nextBusinessDay(kenya, head, LocalDate.of(2027, 12, 28)),
        )
        assertEquals(
            LocalDate.of(2027, 12, 29),
            calendar.nextBusinessDay(kenya, second, LocalDate.of(2027, 12, 28)),
        )
        assertEquals(
            LocalDate.of(2027, 12, 29),
            calendar.nextBusinessDay(kenya, null, LocalDate.of(2027, 12, 28)),
        )
        assertEquals(
            LocalDate.of(2027, 12, 28),
            calendar.previousBusinessDay(kenya, head, LocalDate.of(2027, 12, 30)),
        )
    }

    @Test
    fun `pending, rejected and cancelled closures do not close a day`() {
        val kenya = tenant("KE")
        insertClosure(ClosureRow(kenya, date = LocalDate.of(2027, 12, 20)))
        insertClosure(
            ClosureRow(
                kenya,
                date = LocalDate.of(2027, 12, 21),
                status = "REJECTED",
                acts = Acts(decidedBy = uuidV7(), decisionReason = "Not this day"),
            ),
        )
        val approver = uuidV7()
        insertClosure(
            ClosureRow(
                kenya,
                date = LocalDate.of(2027, 12, 22),
                status = "CANCELLED",
                acts =
                    Acts(
                        decidedBy = approver,
                        cancelledBy = approver,
                        cancellationReason = "Entered in error",
                    ),
            ),
        )

        for (day in 20..22) {
            assertTrue(calendar.isBusinessDay(kenya, null, LocalDate.of(2027, 12, day)))
        }
    }

    @Test
    fun `the weekend stand-in is Saturday and Sunday`() {
        val kenya = tenant("KE")

        assertFalse(calendar.isBusinessDay(kenya, null, LocalDate.of(2027, 12, 25)))
        assertFalse(calendar.isBusinessDay(kenya, null, LocalDate.of(2027, 12, 26)))
        assertTrue(calendar.isBusinessDay(kenya, null, LocalDate.of(2027, 12, 27)))
        assertEquals(
            LocalDate.of(2027, 12, 27),
            calendar.nextBusinessDay(kenya, null, LocalDate.of(2027, 12, 24)),
        )
        assertEquals(
            LocalDate.of(2027, 12, 24),
            calendar.previousBusinessDay(kenya, null, LocalDate.of(2027, 12, 27)),
        )
    }

    @Test
    fun `a branch of another tenant or an unknown organisation is not found`() {
        val kenya = tenant("KE")
        val other = tenant("KE")
        val day = LocalDate.of(2027, 12, 27)

        assertFailsWith<ResourceNotFoundException> {
            calendar.isBusinessDay(kenya, headOffice(other), day)
        }
        assertFailsWith<ResourceNotFoundException> {
            calendar.nextBusinessDay(kenya, uuidV7(), day)
        }
        assertFailsWith<ResourceNotFoundException> {
            calendar.previousBusinessDay(uuidV7(), null, day)
        }
    }

    @Test
    fun `a window with no business day is a conflict naming no date`() {
        val kenya = tenant("KE")
        val first = LocalDate.of(2030, 1, 2)
        for (offset in 0L..370L) {
            insertClosure(approvedRow(kenya, first.plusDays(offset)))
        }

        val forward =
            assertFailsWith<ConflictException> {
                calendar.nextBusinessDay(kenya, null, LocalDate.of(2030, 1, 1))
            }
        assertEquals(BusinessCalendarErrors.NO_BUSINESS_DAY, forward.code)

        val backward =
            assertFailsWith<ConflictException> {
                calendar.previousBusinessDay(kenya, null, LocalDate.of(2031, 1, 7))
            }
        assertEquals(BusinessCalendarErrors.NO_BUSINESS_DAY, backward.code)
    }

    @Test
    fun `a date outside years 1 to 9999 is refused by every method, before any read`() {
        val unknownOrganisation = uuidV7()
        val outside = listOf(LocalDate.MAX, LocalDate.of(10000, 1, 1), LocalDate.of(0, 12, 31))

        for (day in outside) {
            assertFailsWith<IllegalArgumentException> {
                calendar.isBusinessDay(unknownOrganisation, null, day)
            }
            assertFailsWith<IllegalArgumentException> {
                calendar.nextBusinessDay(unknownOrganisation, null, day)
            }
            assertFailsWith<IllegalArgumentException> {
                calendar.previousBusinessDay(unknownOrganisation, null, day)
            }
        }
    }

    @Test
    fun `the first and last days of years 1 and 9999 answer as a business day`() {
        val kenya = tenant("KE")
        val weekend = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)
        for (day in listOf(
            LocalDate.of(9999, 12, 31),
            LocalDate.of(9999, 12, 30),
            LocalDate.of(1, 1, 1),
            LocalDate.of(1, 1, 2),
        )) {
            assertEquals(
                day.dayOfWeek !in weekend,
                calendar.isBusinessDay(kenya, null, day),
            )
        }
    }

    @Test
    fun `a search whose window would leave years 1 to 9999 is refused, one inside them is not`() {
        val kenya = tenant("KE")

        // The window of 9999-12-30 runs into year 10000, so the forward search refuses it.
        assertFailsWith<IllegalArgumentException> {
            calendar.nextBusinessDay(kenya, null, LocalDate.of(9999, 12, 30))
        }
        // The backward window of 0002-06-01 starts at 0001-06-..., inside year 1: it answers.
        assertTrue(
            calendar.previousBusinessDay(kenya, null, LocalDate.of(2, 6, 1)).isBefore(
                LocalDate.of(2, 6, 1),
            ),
        )
        // The backward window of 0001-01-02 starts in year 0, so the backward search refuses it.
        assertFailsWith<IllegalArgumentException> {
            calendar.previousBusinessDay(kenya, null, LocalDate.of(1, 1, 2))
        }
        // The forward window of 9998-12-01 ends in year 9999, so the search answers.
        assertTrue(
            calendar.nextBusinessDay(kenya, null, LocalDate.of(9998, 12, 1)).isAfter(
                LocalDate.of(9998, 12, 1),
            ),
        )
    }

    // KE and TZ tenants are bound to their seeded packs, so the calendar's market (read from the
    // binding) and the country agree (#512's market guard). Any other market has no pack: its
    // tenant is provisioned as Kenyan and its country is moved by the owner.
    private fun tenant(market: String): UUID {
        val admin = tenants.createPlatformOperator()
        if (market == "KE" || market == "TZ") {
            val pack = if (market == "TZ") TenantMarket.TANZANIA else TenantMarket.KENYA
            return tenants.createActiveOrganisation("cal-$market", admin, pack)
        }
        val organisation = tenants.createActiveOrganisation("cal-$market", admin)
        database.ownerDsl
            .update(ORGANISATION)
            .set(ORGANISATION.COUNTRY_CODE, market)
            .where(ORGANISATION.ID.eq(organisation))
            .execute()
        return organisation
    }

    /** An APPROVED closure of [branch] on [day], decided by someone other than the proposer. */
    private fun approvedBranchRow(
        organisation: UUID,
        branch: UUID,
        day: LocalDate,
    ): ClosureRow =
        ClosureRow(
            organisation,
            branch = branch,
            date = day,
            status = "APPROVED",
            acts = Acts(decidedBy = uuidV7()),
        )

    /** A second branch of [organisation], beside the head office the provisioning made. */
    private fun secondBranch(organisation: UUID): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(BRANCH)
            .set(BRANCH.ID, id)
            .set(BRANCH.ORGANISATION_ID, organisation)
            .set(BRANCH.BRANCH_CODE, "B-$id")
            .set(BRANCH.BRANCH_NAME, "Second branch")
            .set(BRANCH.BRANCH_TYPE, "BRANCH")
            .set(BRANCH.STATUS, "ACTIVE")
            .set(BRANCH.TIMEZONE, "Africa/Nairobi")
            .set(BRANCH.CREATED_AT, now)
            .set(BRANCH.UPDATED_AT, now)
            .execute()
        return id
    }
}

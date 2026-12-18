package com.finaxis.platform.lifecycle.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.BUSINESS_CALENDAR_CLOSURE
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.MARKET_PUBLIC_HOLIDAY
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.calendar.BusinessCalendarClosureStore
import com.finaxis.platform.lifecycle.application.calendar.CalendarProfile
import com.finaxis.platform.lifecycle.application.calendar.CalendarProfileSource
import com.finaxis.platform.lifecycle.application.calendar.ClosureFilter
import com.finaxis.platform.lifecycle.application.calendar.MAXIMUM_PAGE_SIZE
import com.finaxis.platform.lifecycle.application.calendar.MarketHolidayFilter
import com.finaxis.platform.lifecycle.application.calendar.MarketHolidayStore
import com.finaxis.platform.lifecycle.application.calendar.NewClosure
import com.finaxis.platform.lifecycle.application.calendar.NewMarketHoliday
import com.finaxis.platform.lifecycle.domain.ClosureStatus
import com.finaxis.platform.lifecycle.domain.MarketHolidayStatus
import com.finaxis.platform.lifecycle.schema.BusinessCalendarRowsSupport
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.dao.DuplicateKeyException
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.DayOfWeek
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The calendar's three stores and the profile source (#507, ADR 0060 D13): holidays, closures and
 * the tenant's calendar profile, through the application role's connection.
 *
 * Holidays are global, so this class owns the markets `MW` and `ZM`, and every holiday date it
 * writes is its own: `MW` in 2027 (none of them inside the December 2027 window the `activeDates`
 * test reads, and one date per test), `MW` 2029 and `ZM` in 2027. Closures are per tenant, and
 * each test makes its own tenant, so no other test's rows are visible to it. A test that moves a
 * tenant's country or business date uses fresh tenants of its own.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqBusinessCalendarStoresIntegrationTests(
    dsl: DSLContext,
    private val holidays: MarketHolidayStore,
    private val closures: BusinessCalendarClosureStore,
    private val profiles: CalendarProfileSource,
    transactionManager: PlatformTransactionManager,
    private val database: IsolatedPostgresDatabase,
) : BusinessCalendarRowsSupport(dsl) {
    @Autowired
    private lateinit var organisationProvisioningService: OrganisationProvisioningService

    private val tenants by lazy {
        TenantAdminOrganisationFixture(
            organisationProvisioningService,
            dsl,
        )
    }
    private val transaction = TransactionTemplate(transactionManager)

    @Test
    fun `a holiday is inserted, renamed and cancelled, and a cancelled date can be reused`() {
        val day = LocalDate.of(2027, 3, 5)
        val holiday = inTransaction { holidays.insert(newHoliday("MW", day, "Founders")) }
        assertEquals(MarketHolidayStatus.ACTIVE, holiday.status)

        val renamed = transaction.execute { holidays.rename(holiday.id, "Founders Day", ACTOR) }
        assertEquals("Founders Day", renamed?.name)
        assertEquals(1L, rowVersionOf(holiday.id), "a rename bumps the row version")

        val cancelled = transaction.execute { holidays.cancel(holiday.id, ACTOR) }
        assertEquals(MarketHolidayStatus.CANCELLED, cancelled?.status)

        val reused = inTransaction { holidays.insert(newHoliday("MW", day, "Founders again")) }
        assertEquals(MarketHolidayStatus.ACTIVE, reused.status)
    }

    @Test
    fun `a rename or cancel of a cancelled holiday returns null`() {
        val holiday =
            inTransaction { holidays.insert(newHoliday("MW", LocalDate.of(2027, 3, 6), "Once")) }
        transaction.execute { holidays.cancel(holiday.id, ACTOR) }

        assertNull(transaction.execute { holidays.rename(holiday.id, "Renamed", ACTOR) })
        assertNull(transaction.execute { holidays.cancel(holiday.id, ACTOR) })
        assertEquals(MarketHolidayStatus.CANCELLED, holidays.findById(holiday.id)?.status)
    }

    @Test
    fun `a second active holiday on the same market and date fails on the unique index`() {
        val day = LocalDate.of(2027, 3, 7)
        inTransaction { holidays.insert(newHoliday("MW", day, "First")) }
        assertFailsWith<DuplicateKeyException> {
            inTransaction { holidays.insert(newHoliday("MW", day, "Second")) }
        }
    }

    @Test
    fun `activeDates reads only the market's active holidays inside the window`() {
        inTransaction {
            holidays.insert(newHoliday("MW", LocalDate.of(2027, 12, 25), "Market day"))
            val cancelled = holidays.insert(newHoliday("MW", LocalDate.of(2027, 12, 26), "Gone"))
            holidays.cancel(cancelled.id, ACTOR)
            holidays.insert(newHoliday("ZM", LocalDate.of(2027, 12, 27), "Other market"))
            holidays.insert(newHoliday("MW", LocalDate.of(2029, 1, 1), "Outside the window"))
        }

        val dates =
            holidays.activeDates("MW", LocalDate.of(2027, 12, 1)..LocalDate.of(2028, 12, 31))

        assertEquals(setOf(LocalDate.of(2027, 12, 25)), dates)
    }

    @Test
    fun `the holiday search filters by market, range and status, ordered by date`() {
        val early = LocalDate.of(2027, 2, 10)
        val late = LocalDate.of(2027, 2, 20)
        inTransaction {
            holidays.insert(newHoliday("MW", early, "Early"))
            val cancelled = holidays.insert(newHoliday("MW", late, "Late"))
            holidays.cancel(cancelled.id, ACTOR)
            holidays.insert(newHoliday("ZM", LocalDate.of(2027, 2, 15), "Zambian"))
        }
        val february =
            MarketHolidayFilter(
                marketCode = "MW",
                from = LocalDate.of(2027, 2, 1),
                to = LocalDate.of(2027, 2, 28),
            )

        assertEquals(listOf(early, late), holidays.search(february).map { it.holidayDate })
        assertEquals(2L, holidays.count(february))
        assertEquals(
            listOf(early),
            holidays
                .search(february.copy(status = MarketHolidayStatus.ACTIVE))
                .map { it.holidayDate },
        )
    }

    @Test
    fun `approvedDates reads tenant-wide closures, plus the branch's only when asked`() {
        val org = tenants.createActiveOrganisation("cal-approved", tenants.createPlatformOperator())
        val branchA = headOffice(org)
        val branchB = uuidV7() // holds no closure: the answer is read by branch key alone
        val tenantWide = LocalDate.of(2031, 5, 24)
        val branchApproved = LocalDate.of(2031, 5, 29)
        inTransaction {
            insertClosure(approvedRow(org, tenantWide))
            insertClosure(
                ClosureRow(
                    org,
                    branch = branchA,
                    date = branchApproved,
                    status = "APPROVED",
                    acts = Acts(decidedBy = uuidV7()),
                ),
            )
            insertClosure(ClosureRow(org, branch = branchA, date = LocalDate.of(2031, 5, 30)))
        }
        val window = LocalDate.of(2031, 5, 1)..LocalDate.of(2031, 5, 31)

        assertEquals(setOf(tenantWide), closures.approvedDates(org, null, window))
        assertEquals(
            setOf(tenantWide, branchApproved),
            closures.approvedDates(org, branchA, window),
        )
        assertEquals(setOf(tenantWide), closures.approvedDates(org, branchB, window))
    }

    @Test
    fun `decide is guarded on PENDING and cancel on APPROVED`() {
        val org = tenants.createActiveOrganisation("cal-guards", tenants.createPlatformOperator())
        val pending = inTransaction { closures.insert(newClosure(org, LocalDate.of(2031, 6, 1))) }
        val approver = uuidV7()

        val approved =
            checkNotNull(
                transaction.execute {
                    closures.decide(pending, ClosureStatus.APPROVED, approver, null)
                },
            )
        assertEquals(ClosureStatus.APPROVED, approved.status)
        assertNull(
            transaction.execute {
                closures.decide(
                    pending,
                    ClosureStatus.APPROVED,
                    approver,
                    null,
                )
            },
            "a decision on a closure that is no longer PENDING changes nothing",
        )

        val cancelled =
            transaction.execute {
                closures.cancel(approved, uuidV7(), "The day is no longer closed")
            }
        assertEquals(ClosureStatus.CANCELLED, cancelled?.status)
        assertNull(
            transaction.execute { closures.cancel(approved, uuidV7(), "Again") },
            "a cancellation of a closure that is no longer APPROVED changes nothing",
        )
    }

    @Test
    fun `a second approved closure for the scope and date fails on the unique index`() {
        val org = tenants.createActiveOrganisation("cal-second", tenants.createPlatformOperator())
        val day = LocalDate.of(2031, 7, 1)
        inTransaction { insertClosure(approvedRow(org, day)) }
        val pending = inTransaction { closures.insert(newClosure(org, day)) }

        assertFailsWith<DuplicateKeyException> {
            transaction.execute { closures.decide(pending, ClosureStatus.APPROVED, uuidV7(), null) }
        }
    }

    @Test
    fun `the closure search restricts to visible branches plus tenant-wide closures`() {
        val org = tenants.createActiveOrganisation("cal-visible", tenants.createPlatformOperator())
        val branchA = headOffice(org)
        val tenantDay = LocalDate.of(2031, 8, 3)
        val branchDay = LocalDate.of(2031, 8, 4)
        inTransaction {
            insertClosure(ClosureRow(org, date = tenantDay))
            insertClosure(ClosureRow(org, branch = branchA, date = branchDay))
        }

        fun datesVisibleTo(visible: Set<UUID>?): List<LocalDate> =
            closures
                .search(ClosureFilter(organisationId = org, visibleBranchIds = visible))
                .map { it.closureDate }

        assertEquals(listOf(tenantDay, branchDay), datesVisibleTo(null))
        assertEquals(listOf(tenantDay), datesVisibleTo(emptySet()))
        assertEquals(listOf(tenantDay), datesVisibleTo(setOf(uuidV7())))
        assertEquals(listOf(tenantDay, branchDay), datesVisibleTo(setOf(branchA)))
        assertEquals(
            2L,
            closures.count(ClosureFilter(organisationId = org, visibleBranchIds = setOf(branchA))),
        )
    }

    @Test
    fun `approvedExists answers by scope, tenant-wide and branch closures apart`() {
        val org = tenants.createActiveOrganisation("cal-exists", tenants.createPlatformOperator())
        val branchA = headOffice(org)
        val tenantDay = LocalDate.of(2032, 1, 4)
        val branchDay = LocalDate.of(2032, 1, 5)
        inTransaction {
            insertClosure(approvedRow(org, tenantDay))
            insertClosure(approvedBranchRow(org, branchA, branchDay))
        }

        assertTrue(closures.approvedExists(org, null, tenantDay))
        assertFalse(closures.approvedExists(org, branchA, tenantDay))
        assertTrue(closures.approvedExists(org, branchA, branchDay))
        assertFalse(closures.approvedExists(org, null, branchDay))
    }

    @Test
    fun `approvedExists is false for a pending, rejected or cancelled closure`() {
        val org =
            tenants.createActiveOrganisation(
                "cal-exists-no",
                tenants.createPlatformOperator(),
            )
        val approver = uuidV7()
        inTransaction {
            insertClosure(ClosureRow(org, date = LocalDate.of(2032, 1, 6)))
            insertClosure(
                ClosureRow(
                    org,
                    date = LocalDate.of(2032, 1, 7),
                    status = "REJECTED",
                    acts = Acts(decidedBy = approver, decisionReason = "Not a closure"),
                ),
            )
            insertClosure(
                ClosureRow(
                    org,
                    date = LocalDate.of(2032, 1, 8),
                    status = "CANCELLED",
                    acts =
                        Acts(
                            decidedBy = approver,
                            cancelledBy = approver,
                            cancellationReason = "No longer closed",
                        ),
                ),
            )
        }

        (6..8).forEach { day ->
            assertFalse(closures.approvedExists(org, null, LocalDate.of(2032, 1, day)))
        }
    }

    @Test
    fun `decide stores a reason only for a rejection and refuses every other combination`() {
        val org = tenants.createActiveOrganisation("cal-reason", tenants.createPlatformOperator())
        val proposer = uuidV7()
        val approver = uuidV7()
        val rejectedPending =
            inTransaction { closures.insert(newClosure(org, LocalDate.of(2032, 2, 1), proposer)) }
        val approvedPending =
            inTransaction { closures.insert(newClosure(org, LocalDate.of(2032, 2, 2), proposer)) }
        val withdrawnPending =
            inTransaction { closures.insert(newClosure(org, LocalDate.of(2032, 2, 3), proposer)) }

        val rejected =
            transaction.execute {
                closures.decide(rejectedPending, ClosureStatus.REJECTED, approver, "Wrong day")
            }
        val approved =
            transaction.execute {
                closures.decide(approvedPending, ClosureStatus.APPROVED, approver, null)
            }
        val withdrawn =
            transaction.execute {
                closures.decide(withdrawnPending, ClosureStatus.WITHDRAWN, proposer, null)
            }
        assertEquals("Wrong day", rejected?.decisionReason)
        assertNull(approved?.decisionReason)
        assertNull(withdrawn?.decisionReason)

        // Refused before any write, so one row still PENDING serves every refusal.
        val refused =
            inTransaction { closures.insert(newClosure(org, LocalDate.of(2032, 2, 4), proposer)) }
        assertFailsWith<IllegalArgumentException> {
            closures.decide(refused, ClosureStatus.APPROVED, approver, "Stray reason")
        }
        assertFailsWith<IllegalArgumentException> {
            closures.decide(refused, ClosureStatus.REJECTED, approver, null)
        }
        assertFailsWith<IllegalArgumentException> {
            closures.decide(refused, ClosureStatus.WITHDRAWN, proposer, "Stray reason")
        }
        assertEquals(ClosureStatus.PENDING, closures.findById(org, refused.id)?.status)
    }

    @Test
    fun `findById and lockById never return another tenant's closure`() {
        val org = tenants.createActiveOrganisation("cal-tenant-a", tenants.createPlatformOperator())
        val other =
            tenants.createActiveOrganisation(
                "cal-tenant-b",
                tenants.createPlatformOperator(),
            )
        val closure =
            inTransaction { closures.insert(newClosure(org, LocalDate.of(2032, 2, 9))) }

        assertEquals(closure.id, closures.findById(org, closure.id)?.id)
        assertNull(closures.findById(other, closure.id))
        assertNull(transaction.execute { closures.lockById(other, closure.id) })
        assertEquals(closure.id, transaction.execute { closures.lockById(org, closure.id) }?.id)
    }

    @Test
    fun `the closure search filters by branch, status and dates, and pages by offset`() {
        val org = tenants.createActiveOrganisation("cal-filter", tenants.createPlatformOperator())
        val branchA = headOffice(org)
        val tenantDay = LocalDate.of(2032, 3, 1)
        val approvedDay = LocalDate.of(2032, 3, 2)
        val branchPendingDay = LocalDate.of(2032, 3, 3)
        inTransaction {
            insertClosure(ClosureRow(org, date = tenantDay))
            insertClosure(approvedBranchRow(org, branchA, approvedDay))
            insertClosure(ClosureRow(org, branch = branchA, date = branchPendingDay))
        }

        fun datesOf(filter: ClosureFilter): List<LocalDate> =
            closures.search(filter).map { it.closureDate }

        assertEquals(
            listOf(approvedDay, branchPendingDay),
            datesOf(ClosureFilter(organisationId = org, branchId = branchA)),
        )
        assertEquals(
            listOf(approvedDay),
            datesOf(ClosureFilter(organisationId = org, status = ClosureStatus.APPROVED)),
        )
        assertEquals(
            listOf(approvedDay, branchPendingDay),
            datesOf(
                ClosureFilter(
                    organisationId = org,
                    from = approvedDay,
                    to = branchPendingDay,
                ),
            ),
        )
        assertEquals(
            listOf(approvedDay),
            datesOf(ClosureFilter(organisationId = org, from = approvedDay, to = approvedDay)),
        )
        assertEquals(3L, closures.count(ClosureFilter(organisationId = org)))
        assertEquals(
            listOf(tenantDay, approvedDay),
            datesOf(ClosureFilter(organisationId = org, size = 2)),
        )
        assertEquals(
            listOf(branchPendingDay),
            datesOf(ClosureFilter(organisationId = org, page = 1, size = 2)),
        )
    }

    @Test
    fun `closures on the same date are ordered by id`() {
        val org = tenants.createActiveOrganisation("cal-tie", tenants.createPlatformOperator())
        val day = LocalDate.of(2032, 4, 1)
        val branch = headOffice(org)
        val ids =
            inTransaction {
                listOf(
                    insertClosure(ClosureRow(org, date = day)),
                    insertClosure(ClosureRow(org, branch = branch, date = day)),
                )
            }

        val found =
            closures
                .search(ClosureFilter(organisationId = org, from = day, to = day))
                .map { it.id.toString() }

        // The database orders uuid by its bytes, which is the lowercase hex string's order.
        assertEquals(ids.map { it.toString() }.sorted(), found)
    }

    @Test
    fun `a decision and a cancellation stamp their time and bump the row version`() {
        val org = tenants.createActiveOrganisation("cal-stamps", tenants.createPlatformOperator())
        val pending = inTransaction { closures.insert(newClosure(org, LocalDate.of(2032, 5, 1))) }
        assertEquals(0L, closureRowVersion(pending.id))

        val approved =
            checkNotNull(
                transaction.execute {
                    closures.decide(pending, ClosureStatus.APPROVED, uuidV7(), null)
                },
            )
        val decidedAt = checkNotNull(approved.decidedAt)
        assertEquals(1L, closureRowVersion(pending.id))
        assertFalse(decidedAt.isBefore(approved.proposedAt))

        val cancelled =
            checkNotNull(
                transaction.execute { closures.cancel(approved, uuidV7(), "No longer closed") },
            )
        val cancelledAt = checkNotNull(cancelled.cancelledAt)
        assertEquals(2L, closureRowVersion(pending.id))
        assertEquals(decidedAt, cancelled.decidedAt, "a cancellation keeps the decision time")
        assertFalse(cancelledAt.isBefore(decidedAt))
    }

    @Test
    fun `a page outside the bounds is refused by both listings`() {
        val org = tenants.createActiveOrganisation("cal-bounds", tenants.createPlatformOperator())
        assertFailsWith<IllegalArgumentException> {
            closures.search(ClosureFilter(organisationId = org, size = 0))
        }
        assertFailsWith<IllegalArgumentException> {
            closures.search(ClosureFilter(organisationId = org, size = MAXIMUM_PAGE_SIZE + 1))
        }
        assertFailsWith<IllegalArgumentException> {
            closures.search(ClosureFilter(organisationId = org, page = -1))
        }
        assertFailsWith<IllegalArgumentException> {
            holidays.search(MarketHolidayFilter(size = 0))
        }
        assertFailsWith<IllegalArgumentException> {
            holidays.search(MarketHolidayFilter(size = MAXIMUM_PAGE_SIZE + 1))
        }
        assertFailsWith<IllegalArgumentException> {
            holidays.search(MarketHolidayFilter(page = -1))
        }
        val capped = ClosureFilter(organisationId = org, size = MAXIMUM_PAGE_SIZE)
        assertEquals(0, closures.search(capped).size)
    }

    @Test
    fun `locking a holiday or a closure outside a transaction is refused`() {
        val org = tenants.createActiveOrganisation("cal-lock", tenants.createPlatformOperator())
        val holiday =
            inTransaction { holidays.insert(newHoliday("MW", LocalDate.of(2027, 3, 8), "Lock")) }
        val closure = inTransaction { closures.insert(newClosure(org, LocalDate.of(2031, 9, 1))) }

        assertFailsWith<IllegalStateException> { holidays.lockById(holiday.id) }
        assertFailsWith<IllegalStateException> { closures.lockById(org, closure.id) }
    }

    @Test
    fun `the profile is the organisation's country and the stand-in weekend`() {
        val org = tenants.createActiveOrganisation("cal-profile", tenants.createPlatformOperator())
        val kenya = CalendarProfile("KE", setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY))

        assertEquals(kenya, profiles.profileOf(org, null))
        assertEquals(kenya, profiles.profileOf(org, headOffice(org)))
    }

    @Test
    fun `a branch of another tenant or an unknown organisation is not found`() {
        val org =
            tenants.createActiveOrganisation(
                "cal-profile-a",
                tenants.createPlatformOperator(),
            )
        val other =
            tenants.createActiveOrganisation("cal-profile-b", tenants.createPlatformOperator())

        assertFailsWith<ResourceNotFoundException> { profiles.profileOf(org, headOffice(other)) }
        assertFailsWith<ResourceNotFoundException> { profiles.profileOf(uuidV7(), null) }
    }

    @Test
    fun `greatestBusinessDateIn reads the latest business date of the market's tenants`() {
        val first = tenants.createActiveOrganisation("cal-rw-1", tenants.createPlatformOperator())
        val second = tenants.createActiveOrganisation("cal-rw-2", tenants.createPlatformOperator())
        moveToMarketWithBusinessDate(first, "RW", LocalDate.of(2030, 1, 1))
        moveToMarketWithBusinessDate(second, "RW", LocalDate.of(2030, 2, 1))

        assertEquals(LocalDate.of(2030, 2, 1), profiles.greatestBusinessDateIn("RW"))
        assertNull(profiles.greatestBusinessDateIn("BI"))
    }

    /** Moves a fresh tenant into [market] and sets its business date, as the table owner. */
    private fun moveToMarketWithBusinessDate(
        organisation: UUID,
        market: String,
        businessDate: LocalDate,
    ) {
        database.ownerDsl
            .update(ORGANISATION)
            .set(ORGANISATION.COUNTRY_CODE, market)
            .where(ORGANISATION.ID.eq(organisation))
            .execute()
        database.ownerDsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, businessDate)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisation))
            .execute()
    }

    private fun rowVersionOf(holidayId: UUID): Long? =
        dsl
            .select(MARKET_PUBLIC_HOLIDAY.ROW_VERSION)
            .from(MARKET_PUBLIC_HOLIDAY)
            .where(MARKET_PUBLIC_HOLIDAY.ID.eq(holidayId))
            .fetchSingle(MARKET_PUBLIC_HOLIDAY.ROW_VERSION)

    private fun newHoliday(
        market: String,
        day: LocalDate,
        name: String,
    ) = NewMarketHoliday(
        marketCode = market,
        holidayDate = day,
        name = name,
        sourceCitation = "Gazette notice for $name",
        actorId = ACTOR,
    )

    private fun newClosure(
        organisation: UUID,
        day: LocalDate,
        proposedBy: UUID = uuidV7(),
    ) = NewClosure(
        organisationId = organisation,
        branchId = null,
        closureDate = day,
        reason = "Closed for the test",
        proposedBy = proposedBy,
    )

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

    private fun closureRowVersion(closureId: UUID): Long? =
        dsl
            .select(BUSINESS_CALENDAR_CLOSURE.ROW_VERSION)
            .from(BUSINESS_CALENDAR_CLOSURE)
            .where(BUSINESS_CALENDAR_CLOSURE.ID.eq(closureId))
            .fetchSingle(BUSINESS_CALENDAR_CLOSURE.ROW_VERSION)

    /** Runs [block] in a transaction for a write whose result is never null. */
    private fun <T : Any> inTransaction(block: () -> T): T =
        checkNotNull(transaction.execute { block() })

    private companion object {
        /** The actor every store write names; the store records it and checks nothing. */
        val ACTOR: UUID = uuidV7()
    }
}

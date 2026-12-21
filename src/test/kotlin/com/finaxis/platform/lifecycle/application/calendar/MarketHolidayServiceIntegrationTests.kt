package com.finaxis.platform.lifecycle.application.calendar

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.application.ResourceNotFoundException
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.MARKET_PUBLIC_HOLIDAY
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.PlatformCaller
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.TenantCaller
import com.finaxis.platform.lifecycle.TenantMarket
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.domain.BusinessCalendarPermissions
import com.finaxis.platform.lifecycle.domain.MarketHolidayStatus
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.jooq.JSONB
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The platform's market holidays over the real stores (#507, ADR 0060 Q7, decisions I and J).
 *
 * Holidays are global, so this class owns the markets `KE`, `TZ` and `UG` in 2099 (and `KE` in
 * November 2099 for the tenant listing). Each test method uses its own dates, so no two methods
 * touch one holiday. A test that needs a market's current date to move makes a fresh tenant and
 * sets that tenant's own market and business date, so no other class sees it move.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class MarketHolidayServiceIntegrationTests(
    private val dsl: DSLContext,
    private val service: MarketHolidayService,
    private val database: IsolatedPostgresDatabase,
    private val clock: Clock,
    private val transactions: PlatformTransactionManager,
    private val organisations: OrganisationProvisioningService,
) {
    private val fixture by lazy { TenantAdminOrganisationFixture(organisations, dsl) }

    @Test
    fun `a platform operator creates, renames and cancels a holiday, recorded with values`() {
        val caller = platformCaller()
        val date = LocalDate.of(2099, 12, 25)
        val created =
            withRequestContext {
                service.create(
                    CreateMarketHolidayCommand(
                        caller,
                        "KE",
                        date,
                        "Christmas Day",
                        "Public Holidays Act (Cap. 110), s. 2",
                    ),
                )
            }
        assertEquals(MarketHolidayStatus.ACTIVE, created.status)

        val renamed = withRequestContext { service.rename(created.id, "Christmas", caller) }
        assertEquals("Christmas", renamed.name)
        val cancelled = withRequestContext { service.cancel(created.id, caller) }
        assertEquals(MarketHolidayStatus.CANCELLED, cancelled.status)
        assertEquals(cancelled, withRequestContext { service.get(created.id, caller) })

        val listed =
            withRequestContext {
                service.list(
                    MarketHolidayFilter(marketCode = "KE", from = date, to = date),
                    caller,
                )
            }
        assertEquals(1L, listed.totalItems)

        assertEquals(
            listOf(
                ChangeRow("market_code", "ADD", null, "\"KE\""),
                ChangeRow("holiday_date", "ADD", null, "\"25-12-2099\""),
                ChangeRow("name", "ADD", null, "\"Christmas Day\""),
                ChangeRow(
                    "source_citation",
                    "ADD",
                    null,
                    "\"Public Holidays Act (Cap. 110), s. 2\"",
                ),
                ChangeRow("status", "ADD", null, "\"ACTIVE\""),
                ChangeRow("name", "MODIFY", "\"Christmas Day\"", "\"Christmas\""),
                ChangeRow("status", "MODIFY", "\"ACTIVE\"", "\"CANCELLED\""),
            ),
            changeRows(created.id),
        )
        assertEquals(
            listOf(
                "market_holiday.create" to "{\"status\": \"ACTIVE\", \"marketCode\": \"KE\"}",
                "market_holiday.rename" to "{\"status\": \"ACTIVE\", \"marketCode\": \"KE\"}",
                "market_holiday.cancel" to "{\"status\": \"CANCELLED\", \"marketCode\": \"KE\"}",
            ),
            auditRows(created.id).map { it.action to it.metadata },
        )
        val audit = auditRows(created.id)
        assertTrue(audit.all { it.organisationId == PlatformOrganisation.ID })
        assertTrue(audit.all { it.severity == "MEDIUM" })
        assertTrue(audit.all { it.reason == null && it.before == null && it.after == null })
    }

    @Test
    fun `a holiday on or before the market's current date is refused`() {
        val caller = platformCaller()
        val today = LocalDate.now(clock.withZone(ZoneOffset.UTC))

        // No Ugandan tenant exists yet, so only the UTC rule applies in this market.
        assertRefused(BusinessCalendarErrors.MARKET_HOLIDAY_DATE_NOT_FUTURE) {
            create(caller, "UG", today.plusDays(1))
        }
        // The service reads the clock again, so the UTC day can turn between the two reads and
        // move its "tomorrow" past today plus two. Today plus three is accepted either way.
        val accepted = create(caller, "UG", today.plusDays(3))
        assertEquals(today.plusDays(3), accepted.holidayDate)

        // A Ugandan tenant whose business date is 1 June 2099 moves the market's date to there. The
        // market reads the greatest business date of its tenants, so the assertion below is on this
        // test's own tenant (found by its id), not on the absence of other Ugandan organisations.
        val tenant = tenantIn("UG")
        setBusinessDate(tenant, LocalDate.of(2099, 6, 1))
        assertEquals(
            LocalDate.of(2099, 6, 1),
            dsl
                .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
                .from(BUSINESS_DATE)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(tenant))
                .fetchSingle()
                .value1(),
        )
        assertRefused(BusinessCalendarErrors.MARKET_HOLIDAY_DATE_NOT_FUTURE) {
            create(caller, "UG", LocalDate.of(2099, 5, 31))
        }
        assertRefused(BusinessCalendarErrors.MARKET_HOLIDAY_DATE_NOT_FUTURE) {
            create(caller, "UG", LocalDate.of(2099, 6, 1))
        }
        val afterBusinessDate = create(caller, "UG", LocalDate.of(2099, 6, 2))
        assertEquals(LocalDate.of(2099, 6, 2), afterBusinessDate.holidayDate)

        // Cancelling refuses a holiday the market has since reached.
        setBusinessDate(tenant, LocalDate.of(2099, 6, 10))
        assertRefused(BusinessCalendarErrors.MARKET_HOLIDAY_DATE_NOT_FUTURE) {
            withRequestContext { service.cancel(afterBusinessDate.id, caller) }
        }
        assertEquals(
            MarketHolidayStatus.ACTIVE,
            withRequestContext { service.get(afterBusinessDate.id, caller) }.status,
        )

        // A rename moves no due date, so it is allowed at a date the market has reached.
        val renamed =
            withRequestContext { service.rename(afterBusinessDate.id, "Renamed UG", caller) }
        assertEquals("Renamed UG", renamed.name)
        assertEquals(LocalDate.of(2099, 6, 2), renamed.holidayDate)
        assertEquals(MarketHolidayStatus.ACTIVE, renamed.status)
    }

    @Test
    fun `renaming a holiday to its own name writes no audit, change or update`() {
        val caller = platformCaller()
        val holiday = create(caller, "KE", LocalDate.of(2099, 12, 24))
        val auditBefore = auditRows(holiday.id).size
        val changesBefore = changeRows(holiday.id).size
        val updatedBefore = updatedAt(holiday.id)

        val same = withRequestContext { service.rename(holiday.id, holiday.name, caller) }

        assertEquals(holiday.name, same.name)
        assertEquals(auditBefore, auditRows(holiday.id).size)
        assertEquals(changesBefore, changeRows(holiday.id).size)
        assertEquals(updatedBefore, updatedAt(holiday.id))
    }

    @Test
    fun `a second active holiday for the market and date is a conflict`() {
        val caller = platformCaller()
        val date = LocalDate.of(2099, 12, 26)
        val first = create(caller, "KE", date)

        assertRefused(BusinessCalendarErrors.MARKET_HOLIDAY_EXISTS) {
            create(caller, "KE", date)
        }

        // A cancelled holiday frees its date, so the same market and date can be re-declared.
        withRequestContext { service.cancel(first.id, caller) }
        assertEquals(MarketHolidayStatus.ACTIVE, create(caller, "KE", date).status)
    }

    @Test
    fun `an invalid market, a blank name and an oversized citation are refused`() {
        val caller = platformCaller()
        val date = LocalDate.of(2099, 12, 27)
        val before = recordCount()

        for (market in listOf("ZZ", "ke", "XX")) {
            assertRefused(BusinessCalendarErrors.MARKET_HOLIDAY_MARKET_INVALID) {
                create(caller, market, date)
            }
        }
        assertRefused(BusinessCalendarErrors.MARKET_HOLIDAY_TEXT_INVALID) {
            create(caller, "KE", date, name = " ")
        }
        assertRefused(BusinessCalendarErrors.MARKET_HOLIDAY_TEXT_INVALID) {
            create(caller, "KE", date, citation = "c".repeat(501))
        }
        assertRefused(BusinessCalendarErrors.MARKET_HOLIDAY_TEXT_INVALID) {
            create(caller, "KE", date, name = "n".repeat(201))
        }
        assertEquals(before, recordCount())

        // The bounds count code points, so 200 emoji are a valid name and 201 are not.
        val boundary = create(caller, "KE", date, name = "\uD83D\uDE00".repeat(200))
        assertEquals(200, boundary.name.codePointCount(0, boundary.name.length))
        assertRefused(BusinessCalendarErrors.MARKET_HOLIDAY_TEXT_INVALID) {
            create(caller, "KE", LocalDate.of(2099, 12, 31), name = "\uD83D\uDE00".repeat(201))
        }
    }

    @Test
    fun `renaming or cancelling a cancelled holiday is a conflict`() {
        val caller = platformCaller()
        val holiday = create(caller, "KE", LocalDate.of(2099, 12, 28))
        withRequestContext { service.cancel(holiday.id, caller) }

        assertRefused(BusinessCalendarErrors.MARKET_HOLIDAY_NOT_ACTIVE) {
            withRequestContext { service.rename(holiday.id, "Renamed", caller) }
        }
        assertRefused(BusinessCalendarErrors.MARKET_HOLIDAY_NOT_ACTIVE) {
            withRequestContext { service.cancel(holiday.id, caller) }
        }
    }

    @Test
    fun `a caller without the manage permission is refused by name before any lookup`() {
        val viewer = seedUser("holiday-viewer")
        fixture.grantPlatformPermissionsExactly(viewer, BusinessCalendarPermissions.VIEW)
        val unknown = uuidV7()
        assertNamed403(BusinessCalendarPermissions.MARKET_HOLIDAY_MANAGE) {
            create(
                PlatformCaller(viewer, PlatformOrganisation.ID),
                "KE",
                LocalDate.of(2099, 12, 30),
            )
        }
        assertNamed403(BusinessCalendarPermissions.MARKET_HOLIDAY_MANAGE) {
            withRequestContext {
                service.cancel(
                    unknown,
                    PlatformCaller(viewer, PlatformOrganisation.ID),
                )
            }
        }
        assertNamed403(BusinessCalendarPermissions.MARKET_HOLIDAY_MANAGE) {
            withRequestContext {
                service.rename(unknown, "Any", PlatformCaller(viewer, PlatformOrganisation.ID))
            }
        }
        // The permission is checked before validation: an invalid market and a blank name still
        // answer with the named permission, not with the validation refusal.
        assertNamed403(BusinessCalendarPermissions.MARKET_HOLIDAY_MANAGE) {
            create(
                PlatformCaller(viewer, PlatformOrganisation.ID),
                "ZZ",
                LocalDate.of(2099, 12, 30),
                name = " ",
            )
        }

        val manager = seedUser("holiday-manager")
        fixture.grantPlatformPermissionsExactly(
            manager,
            BusinessCalendarPermissions.MARKET_HOLIDAY_MANAGE,
        )
        assertNamed403(BusinessCalendarPermissions.VIEW) {
            create(
                PlatformCaller(manager, PlatformOrganisation.ID),
                "KE",
                LocalDate.of(2099, 12, 30),
            )
        }
        assertNamed403(BusinessCalendarPermissions.VIEW) {
            withRequestContext {
                service.get(unknown, PlatformCaller(manager, PlatformOrganisation.ID))
            }
        }
        assertNamed403(BusinessCalendarPermissions.VIEW) {
            withRequestContext {
                service.list(
                    MarketHolidayFilter(marketCode = "KE"),
                    PlatformCaller(manager, PlatformOrganisation.ID),
                )
            }
        }
    }

    @Test
    fun `a fully authorised caller reads an unknown holiday id as not found`() {
        assertFailsWith<ResourceNotFoundException> {
            withRequestContext { service.get(uuidV7(), platformCaller()) }
        }
    }

    @Test
    fun `a failure after a holiday's write rolls back its audit and change rows`() {
        val caller = platformCaller()
        val date = LocalDate.of(2099, 12, 29)
        val auditBefore = auditCount("market_holiday.create")
        val changesBefore = recordCount()

        assertFailsWith<IllegalStateException> {
            withRequestContext {
                TransactionTemplate(transactions).execute<Unit> {
                    service.create(
                        CreateMarketHolidayCommand(caller, "KE", date, "Rolled back", "Citation"),
                    )
                    error("forced after the write")
                }
            }
        }

        assertFalse(
            dsl.fetchExists(
                MARKET_PUBLIC_HOLIDAY,
                MARKET_PUBLIC_HOLIDAY.MARKET_CODE
                    .eq("KE")
                    .and(MARKET_PUBLIC_HOLIDAY.HOLIDAY_DATE.eq(date)),
            ),
        )
        assertEquals(auditBefore, auditCount("market_holiday.create"))
        assertEquals(changesBefore, recordCount())
    }

    @Test
    fun `a year outside 1 to 9999 and a reversed window are refused before any read or write`() {
        val caller = platformCaller()
        val before = recordCount()

        assertRefused(BusinessCalendarErrors.DATE_OUT_OF_RANGE) {
            create(caller, "TZ", LocalDate.of(10000, 1, 1))
        }
        assertEquals(before, recordCount())

        // A reversed window is a 400 from the service too, so a route that skips the web check
        // still answers a named 400 and not a 500.
        val reversed =
            MarketHolidayFilter(
                from = LocalDate.of(2099, 12, 31),
                to = LocalDate.of(2099, 12, 1),
            )
        assertRefused("invalid_parameter") {
            withRequestContext { service.list(reversed, caller) }
        }
    }

    @Test
    fun `a tenant reads only its market's active holidays, paginated by date`() {
        val caller = platformCaller()
        create(caller, "KE", LocalDate.of(2099, 11, 10))
        val kenyaLater = create(caller, "KE", LocalDate.of(2099, 11, 11))
        val retired = create(caller, "KE", LocalDate.of(2099, 11, 12))
        withRequestContext { service.cancel(retired.id, caller) }
        create(caller, "TZ", LocalDate.of(2099, 11, 10))

        val kenya = tenantIn("KE")
        val reader = seedUser("calendar-reader")
        fixture.grantTenantPermissionsExactly(kenya, reader, BusinessCalendarPermissions.VIEW)
        val tenantCaller = TenantCaller(reader, kenya)
        val firstPage =
            withRequestContext {
                service.listForTenant(
                    LocalDate.of(2099, 11, 1),
                    LocalDate.of(2099, 11, 30),
                    0,
                    1,
                    tenantCaller,
                )
            }
        assertEquals(2L, firstPage.totalItems)
        assertEquals(1, firstPage.items.size)
        assertEquals(LocalDate.of(2099, 11, 10), firstPage.items.single().holidayDate)
        val secondPage =
            withRequestContext {
                service.listForTenant(
                    LocalDate.of(2099, 11, 1),
                    LocalDate.of(2099, 11, 30),
                    1,
                    1,
                    tenantCaller,
                )
            }
        assertEquals(kenyaLater.id, secondPage.items.single().id)

        val tanzania = tenantIn("TZ")
        val tzReader = seedUser("calendar-reader-tz")
        fixture.grantTenantPermissionsExactly(tanzania, tzReader, BusinessCalendarPermissions.VIEW)
        val tzPage =
            withRequestContext {
                service.listForTenant(
                    LocalDate.of(2099, 11, 1),
                    LocalDate.of(2099, 11, 30),
                    0,
                    25,
                    TenantCaller(tzReader, tanzania),
                )
            }
        assertEquals(1L, tzPage.totalItems)
        assertEquals("TZ", tzPage.items.single().marketCode)

        val stranger = seedUser("calendar-stranger")
        fixture.grantTenantPermissionsExactly(kenya, stranger)
        assertNamed403(BusinessCalendarPermissions.VIEW) {
            withRequestContext {
                service.listForTenant(null, null, 0, 25, TenantCaller(stranger, kenya))
            }
        }
    }

    /** The platform operator of a test: holds every platform code, as `PLATFORM_SUPER_ADMIN`. */
    private fun platformCaller(): PlatformCaller =
        PlatformCaller(fixture.createPlatformOperator("holiday-operator"), PlatformOrganisation.ID)

    private fun create(
        caller: PlatformCaller,
        market: String,
        date: LocalDate,
        name: String = "Holiday $market",
        citation: String = "Public Holidays Act, s. 1",
    ): MarketHoliday =
        withRequestContext {
            service.create(CreateMarketHolidayCommand(caller, market, date, name, citation))
        }

    // A tenant whose market is [market]. KE and TZ are bound to their seeded packs, so the
    // calendar's market (read from the binding) and the country agree. Any other market has no
    // pack, so its tenant is provisioned as Kenyan and its country is moved by the owner.
    private fun tenantIn(market: String): UUID {
        val admin = fixture.createPlatformOperator("calendar-tenant-admin")
        if (market == "KE" || market == "TZ") {
            val pack = if (market == "TZ") TenantMarket.TANZANIA else TenantMarket.KENYA
            return withRequestContext { fixture.createActiveOrganisation("calendar", admin, pack) }
        }
        val organisation =
            withRequestContext { fixture.createActiveOrganisation("calendar", admin) }
        database.ownerDsl
            .update(ORGANISATION)
            .set(ORGANISATION.COUNTRY_CODE, market)
            .where(ORGANISATION.ID.eq(organisation))
            .execute()
        return organisation
    }

    private fun setBusinessDate(
        organisation: UUID,
        date: LocalDate,
    ) {
        database.ownerDsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisation))
            .execute()
    }

    /** A platform user holding no platform role: the caller of a refusal test. */
    private fun seedUser(label: String): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "$label-$id")
            .set(USER_ACCOUNT.EMAIL, "$label-$id@calendar.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, label)
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        return id
    }

    private fun assertRefused(
        code: String,
        act: () -> Any,
    ) {
        val refusal = assertFailsWith<ApplicationException> { act() }
        assertEquals(code, refusal.code)
    }

    private fun assertNamed403(
        permissionCode: String,
        act: () -> Any,
    ) {
        val refusal = assertFailsWith<MissingPermissionException> { act() }
        assertEquals(permissionCode, refusal.permissionCode)
        assertEquals("Missing permission: $permissionCode.", refusal.message)
    }

    private fun recordCount(): Int =
        dsl.fetchCount(
            CONFIGURATION_CHANGE,
            CONFIGURATION_CHANGE.ENTITY_TYPE.eq("MARKET_PUBLIC_HOLIDAY"),
        )

    private fun updatedAt(holidayId: UUID): OffsetDateTime? =
        dsl
            .select(MARKET_PUBLIC_HOLIDAY.UPDATED_AT)
            .from(MARKET_PUBLIC_HOLIDAY)
            .where(MARKET_PUBLIC_HOLIDAY.ID.eq(holidayId))
            .fetchSingle()
            .value1()

    private fun auditCount(action: String): Int =
        dsl.fetchCount(AUDIT_EVENT, AUDIT_EVENT.ACTION.eq(action))

    private fun changeRows(entityId: UUID): List<ChangeRow> =
        dsl
            .select(
                CONFIGURATION_CHANGE.COLUMN_AFFECTED,
                CONFIGURATION_CHANGE.CHANGE_KIND,
                CONFIGURATION_CHANGE.OLD_VALUE,
                CONFIGURATION_CHANGE.NEW_VALUE,
            ).from(CONFIGURATION_CHANGE)
            .where(CONFIGURATION_CHANGE.ORGANISATION_ID.eq(PlatformOrganisation.ID))
            .and(CONFIGURATION_CHANGE.ENTITY_ID.eq(entityId))
            .orderBy(CONFIGURATION_CHANGE.ID)
            .fetch { row ->
                ChangeRow(
                    column = requireNotNull(row.value1()),
                    kind = requireNotNull(row.value2()),
                    oldValue = row.value3()?.data(),
                    newValue = row.value4()?.data(),
                )
            }

    private fun auditRows(resourceId: UUID): List<AuditRow> =
        dsl
            .select(
                AUDIT_EVENT.ACTION,
                AUDIT_EVENT.ORGANISATION_ID,
                AUDIT_EVENT.SEVERITY,
                AUDIT_EVENT.METADATA_JSONB,
                AUDIT_EVENT.REASON,
                AUDIT_EVENT.BEFORE_JSONB,
                AUDIT_EVENT.AFTER_JSONB,
            ).from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ENTITY_ID.eq(resourceId))
            .orderBy(AUDIT_EVENT.EVENT_TIME, AUDIT_EVENT.ID)
            .fetch { row ->
                AuditRow(
                    action = requireNotNull(row.value1()),
                    organisationId = requireNotNull(row.value2()),
                    severity = requireNotNull(row.value3()),
                    metadata = row.value4()?.data(),
                    reason = row.value5(),
                    before = row.value6(),
                    after = row.value7(),
                )
            }

    private data class ChangeRow(
        val column: String,
        val kind: String,
        val oldValue: String?,
        val newValue: String?,
    )

    private data class AuditRow(
        val action: String,
        val organisationId: UUID,
        val severity: String,
        val metadata: String?,
        val reason: String?,
        val before: JSONB?,
        val after: JSONB?,
    )
}

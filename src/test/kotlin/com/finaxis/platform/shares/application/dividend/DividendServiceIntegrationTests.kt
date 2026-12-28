package com.finaxis.platform.shares.application.dividend

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.DIVIDEND_ALLOCATION
import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION
import com.finaxis.platform.shares.DividendFixture
import com.finaxis.platform.shares.DividendFixture.Companion.YEAR_END
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.adapter.outbound.persistence.JooqDividendDeclarationStore
import com.finaxis.platform.shares.application.query.DividendDeclarationView
import com.finaxis.platform.shares.application.query.DividendQueryService
import com.finaxis.platform.shares.application.query.ShareActor
import com.finaxis.platform.shares.domain.DividendDeclarationStatus
import com.finaxis.platform.shares.domain.SharePermissions
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A draft dividend on PostgreSQL (#559, ADR 0064 S6, S21): what each basis gives by hand, who
 * earns, which run counts, and what refuses a declaration.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DividendServiceIntegrationTests(
    private val dsl: DSLContext,
    private val dividends: DividendDeclarationService,
    private val reads: DividendQueryService,
    private val dependants: JooqDividendDeclarationStore,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = DividendFixture(context, dsl, database)

    @Test
    fun `the year-end basis pays the balance of the last day of the year`() {
        val society = fixture.society()
        val steady = fixture.holder(society, "M-1", JANUARY to "1000", JULY_END to "500")
        val late = fixture.holder(society, "M-2", YEAR_END to "1000.10")
        fixture.holder(society, "M-3", YEAR_END.plusDays(1) to "900")
        fixture.holder(society, "M-4", JANUARY to "700", JULY_END to "-700")

        val (actor, view) = society.computed("8")

        // 1500.00 x 8% = 120.00; 1000.10 x 8% = 80.008, rounded down.
        assertEquals(mapOf(steady to "120", late to "80"), earned(actor, view))
        assertEquals("200", view.declaration.totalDeclared.plain())
        assertFalse(view.declaration.computing)
        assertEquals("1000", view.source?.amount.plain())
    }

    @Test
    fun `the weighted average pays the mean of twelve month ends, those who left included`() {
        val society = fixture.society("WEIGHTED_AVERAGE", "HELD_DURING_YEAR")
        val steady = fixture.holder(society, "M-1", JANUARY to "1000", JULY_END to "500")
        val late = fixture.holder(society, "M-2", YEAR_END to "1000.10")
        fixture.holder(society, "M-3", YEAR_END.plusDays(1) to "900")
        val left = fixture.holder(society, "M-4", JANUARY to "700", JULY_END to "-700")

        val (actor, view) = society.computed("8")

        // Six month ends at 1000 and six at 1500: 15000 / 12 x 8% = 100.00.
        // One month end at 1000.10: 1000.10 / 12 x 8% = 6.667, rounded down.
        // Six month ends at 700, then none: 4200 / 12 x 8% = 28.00.
        val expected = mapOf(steady to "100", late to "6.66", left to "28")
        assertEquals(expected, earned(actor, view))
        assertEquals("134.66", view.declaration.totalDeclared.plain())
    }

    @Test
    fun `the weighted average leaves out who holds nothing at the end when the by-laws say so`() {
        val society = fixture.society("WEIGHTED_AVERAGE", "HOLDER_AT_YEAR_END")
        val steady = fixture.holder(society, "M-1", JANUARY to "1200")
        fixture.holder(society, "M-4", JANUARY to "700", JULY_END to "-700")

        val (actor, view) = society.computed("10")

        assertEquals(mapOf(steady to "120"), earned(actor, view))
    }

    @Test
    fun `each product earns at its own rate and one without a rate earns nothing`() {
        val society = fixture.society()
        val (second, third) =
            listOf("SEC", "THR").map { fixture.shares.product(society.tenant, it) }
        val ordinary = fixture.holder(society, "M-1", JANUARY to "1000")
        val other = fixture.holder(society, "M-2", JANUARY to "1000", product = second)
        fixture.holder(society, "M-3", JANUARY to "1000", product = third)
        val actor = society.preparer()

        val draft =
            dividends.declare(
                actor,
                fixture.appropriation(society),
                listOf(rate(society.product, "8"), rate(second, "2.5")),
            )
        fixture.compute(society, draft.id, 1)

        val view = reads.get(actor, draft.id)
        assertEquals(mapOf(ordinary to "80", other to "25"), earned(actor, view))
    }

    @Test
    fun `declaring writes the appropriation, so a reversal already begun starts again`() {
        val society = fixture.society()
        fixture.holder(society, "M-1", JANUARY to "1000")
        val appropriation = fixture.appropriation(society)
        val before = writer(appropriation)

        val draft = dividends.declare(society.preparer(), appropriation, society.at("8"))
        assertNotEquals(before, writer(appropriation))

        val declared = writer(appropriation)
        dividends.recompute(society.preparer(), draft.id)
        assertEquals(declared, writer(appropriation), "the dividend already rests on it")
    }

    /** The transaction that last wrote the row of [appropriation]. */
    private fun writer(appropriation: UUID): String? =
        dsl
            .select(DSL.field("xmin::text", String::class.java))
            .from(SURPLUS_APPROPRIATION)
            .where(SURPLUS_APPROPRIATION.ID.eq(appropriation))
            .fetchSingle()
            .value1()

    @Test
    fun `only the run last asked for counts, and only while it is a draft`() {
        val society = fixture.society()
        val account = fixture.holder(society, "M-1", JANUARY to "1000")
        val appropriation = fixture.appropriation(society)
        val actor = society.preparer()
        val draft = dividends.declare(actor, appropriation, society.at("8"))
        val organisation = society.id

        dividends.setRates(actor, draft.id, society.at("5"))
        fixture.compute(society, draft.id, 1)
        assertTrue(reads.get(actor, draft.id).declaration.computing, "run 1 is out of date")
        assertNull(reads.get(actor, draft.id).declaration.totalDeclared)
        repeat(2) { fixture.compute(society, draft.id, 2) }
        assertEquals(mapOf(account to "50"), earned(actor, reads.get(actor, draft.id)))
        assertEquals(1, rows(draft.id))

        assertEquals(3, dividends.recompute(actor, draft.id).requestedRun)
        assertEquals(mapOf(account to "50"), earned(actor, reads.get(actor, draft.id)))
        assertTrue(dependants.restOn(organisation, appropriation))
        dividends.cancel(actor, draft.id)
        fixture.compute(society, draft.id, 3)
        assertEquals(1, rows(draft.id), "a cancelled dividend is not computed")
        assertFalse(dependants.restOn(organisation, appropriation))
        refused(DividendErrors.NOT_DRAFT) { dividends.recompute(actor, draft.id) }
        refused(DividendErrors.NOT_DRAFT) { dividends.cancel(actor, draft.id) }

        assertEquals(
            listOf(
                "dividend.declare",
                "dividend.set_rates",
                "dividend.recompute",
                "dividend.cancel",
            ),
            audited(draft.id),
        )
        val again = dividends.declare(actor, appropriation, society.at("8"))
        assertEquals(DividendDeclarationStatus.DRAFT, again.status)
        refused(DividendErrors.ALREADY_DECLARED) {
            dividends.declare(actor, appropriation, society.at("8"))
        }
    }

    @Test
    fun `a dividend needs a posted appropriation with money set aside for one`() {
        val society = fixture.society()
        fixture.holder(society, "M-1", JANUARY to "1000")
        val actor = society.preparer()
        val without = fixture.appropriation(society, dividend = null)

        refused(DividendErrors.NOT_APPROPRIATED) {
            dividends.declare(actor, uuidV7(), society.at("8"))
        }
        refused(DividendErrors.NOT_APPROPRIATED) {
            dividends.declare(actor, without, society.at("8"))
        }
    }

    @Test
    fun `the by-laws and the pack have to say how a dividend is shared out`() {
        listOf(
            fixture.society(basis = null) to "member.bylaw_parameter_missing",
            fixture.society(eligibility = null) to "member.bylaw_parameter_missing",
            fixture.society(allowed = null) to "regulatory.parameter_missing",
            fixture.society("WEIGHTED_AVERAGE", allowed = """["YEAR_END_BALANCE"]""") to
                DividendErrors.BASIS_NOT_ALLOWED,
        ).forEach { (society, code) ->
            fixture.holder(society, "M-1", JANUARY to "1000")
            val appropriation = fixture.appropriation(society)
            refused(code) {
                dividends.declare(society.preparer(), appropriation, society.at("8"))
            }
        }
    }

    @Test
    fun `a year only partly in the system has a year-end balance and no average`() {
        listOf("YEAR_END_BALANCE" to true, "WEIGHTED_AVERAGE" to false).forEach { (basis, ok) ->
            val society = fixture.society(basis)
            val account = fixture.holder(society, "M-1", JANUARY to "1000")
            fixture.move(society, account, JULY_END, "500", "OPENING")
            val appropriation = fixture.appropriation(society)
            val actor = society.preparer()
            if (ok) {
                dividends.declare(actor, appropriation, society.at("8"))
            } else {
                refused(DividendErrors.YEAR_INCOMPLETE) {
                    dividends.declare(actor, appropriation, society.at("8"))
                }
            }
        }
    }

    @Test
    fun `the rates are one admissible percentage for each known product`() {
        val society = fixture.society()
        val actor = society.preparer()
        listOf(
            emptyList(),
            society.at("100.01"),
            society.at("-1"),
            society.at("1.00001"),
            society.at("8") + society.at("9"),
        ).forEach {
            refused(DividendErrors.RATES_INVALID) { dividends.declare(actor, uuidV7(), it) }
        }
        refused(DividendErrors.PRODUCT_UNKNOWN) {
            dividends.declare(actor, uuidV7(), listOf(rate(uuidV7(), "8")))
        }
    }

    @Test
    fun `preparing and seeing a dividend are permissions of their own, tenant-wide`() {
        val society = fixture.society()
        val viewer =
            ShareActor(
                fixture.shares.officer(society.id, SharePermissions.DIVIDEND_VIEW),
                society.id,
            )
        val stranger = ShareActor(society.poster, society.id)
        val atBranch =
            ShareActor(
                fixture.shares.officer(
                    society.id,
                    SharePermissions.DIVIDEND_PREPARE,
                    branch = society.branch,
                ),
                society.id,
            )

        assertEquals(0, reads.list(viewer, null, 0, 25).totalItems)
        listOf<() -> Unit>(
            { dividends.declare(viewer, uuidV7(), society.at("8")) },
            { dividends.setRates(viewer, uuidV7(), society.at("8")) },
            { dividends.recompute(viewer, uuidV7()) },
            { dividends.cancel(atBranch, uuidV7()) },
            { reads.list(stranger, null, 0, 25) },
            { reads.get(stranger, uuidV7()) },
            { reads.allocations(atBranch, uuidV7(), null, 0, 25) },
        ).forEach { act -> refused("forbidden", act) }
        refused("resource_not_found") { reads.get(viewer, uuidV7()) }
    }

    private fun Society.preparer() = ShareActor(fixture.preparer(this), id)

    private fun Society.at(percent: String) = listOf(rate(product, percent))

    private fun rate(
        product: UUID,
        percent: String,
    ) = DividendRate(product, BigDecimal(percent))

    /** The dividend of [this] society's year at [percent], computed once. */
    private fun Society.computed(percent: String): Pair<ShareActor, DividendDeclarationView> {
        val actor = preparer()
        val draft = dividends.declare(actor, fixture.appropriation(this), at(percent))
        assertTrue(reads.get(actor, draft.id).declaration.computing)
        fixture.compute(this, draft.id, draft.requestedRun)
        return actor to reads.get(actor, draft.id)
    }

    private fun earned(
        actor: ShareActor,
        view: DividendDeclarationView,
    ): Map<UUID, String?> =
        reads
            .allocations(actor, view.declaration.id, null, 0, 25)
            .items
            .associate { it.shareAccountId to it.gross.plain() }

    private fun rows(declaration: UUID): Int =
        dsl.fetchCount(
            DIVIDEND_ALLOCATION,
            DIVIDEND_ALLOCATION.DIVIDEND_DECLARATION_ID.eq(declaration),
        )

    private fun audited(declaration: UUID): List<String?> =
        dsl
            .select(AUDIT_EVENT.ACTION)
            .from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ENTITY_ID.eq(declaration))
            .orderBy(AUDIT_EVENT.EVENT_TIME)
            .fetch(AUDIT_EVENT.ACTION)

    private fun refused(
        code: String,
        block: () -> Unit,
    ) = assertEquals(code, assertFailsWith<ApplicationException> { block() }.code)

    private fun BigDecimal?.plain(): String? = this?.stripTrailingZeros()?.toPlainString()

    private companion object {
        val JANUARY: LocalDate = LocalDate.of(2092, 1, 15)
        val JULY_END: LocalDate = LocalDate.of(2092, 7, 31)
    }
}

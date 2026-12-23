package com.finaxis.platform.accounting.application.appropriation

import com.finaxis.platform.accounting.application.posting.PostingErrorCodes
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.AppropriationLine
import com.finaxis.platform.accounting.domain.AppropriationLineKind
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.domain.SurplusSource
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.id.uuidV7
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The pure rules of a surplus appropriation (#524). */
class AppropriationPolicyTests {
    private val reserve = account(designation = GlAccountDesignation.STATUTORY_RESERVE)
    private val general = account()

    @Test
    fun `the minimum is the percentage of the surplus, rounded up to the minor unit`() {
        assertMinimum("1000.00", "5000", "20")
        // 0.2 x 0.01 is 0.002: never rounded down to nothing.
        assertMinimum("0.01", "0.01", "20")
        assertMinimum("8.01", "40.0001", "20")
        assertMinimum("0", "0", "20")
        assertMinimum("0", "-600", "20")
        assertMinimum("0.00", "5000", "0")
    }

    @Test
    fun `year ends are a year apart by the calendar, whichever is asked first`() {
        fun close(
            one: String,
            other: String,
        ): Boolean {
            val first = LocalDate.parse(one)
            val second = LocalDate.parse(other)
            val answer = AppropriationPolicy.lessThanAYearApart(first, second)
            assertEquals(answer, AppropriationPolicy.lessThanAYearApart(second, first))
            return answer
        }

        assertEquals(false, close("2025-12-31", "2026-12-31"))
        assertEquals(true, close("2025-12-31", "2026-12-30"))
        assertEquals(false, close("2024-02-29", "2025-02-28"))
        assertEquals(false, close("2023-02-28", "2024-02-29"))
        assertEquals(false, close("2023-02-28", "2024-02-28"))
        assertEquals(true, close("2024-02-29", "2025-02-27"))
        assertEquals(true, close("2025-12-27", "2026-12-26"))
    }

    @Test
    fun `the AGM follows the year end and the posting follows the AGM`() {
        val end = LocalDate.of(2026, 12, 31)
        AppropriationPolicy.requireDates(end, end.plusDays(1), end.plusDays(1))
        listOf(end to end.plusDays(2), end.plusDays(2) to end.plusDays(1)).forEach { (agm, on) ->
            val failure =
                assertFailsWith<InvalidOperationException> {
                    AppropriationPolicy.requireDates(end, agm, on)
                }
            assertEquals(PostingErrorCodes.APPROPRIATION_DATES_INVALID, failure.code)
        }
    }

    @Test
    fun `a declared figure goes with the DECLARED source and only with it`() {
        AppropriationPolicy.requireDeclaredFigure(SurplusSource.LEDGER, null)
        AppropriationPolicy.requireDeclaredFigure(SurplusSource.DECLARED, BigDecimal("-1"))
        listOf(SurplusSource.LEDGER to BigDecimal.ONE, SurplusSource.DECLARED to null)
            .forEach { (source, figure) ->
                val failure =
                    assertFailsWith<InvalidOperationException> {
                        AppropriationPolicy.requireDeclaredFigure(source, figure)
                    }
                assertEquals(
                    PostingErrorCodes.APPROPRIATION_SURPLUS_SOURCE_INVALID,
                    failure.code,
                )
            }
    }

    @Test
    fun `lines are one or more, at most twenty transfers, positive and within the minor unit`() {
        require(listOf(statutory("1.00"), transfer(2, "0.01")))
        require(
            (1..AppropriationPolicy.MAX_TRANSFERS).map { transfer(it, "1") },
        )
        refused(emptyList())
        refused((1..AppropriationPolicy.MAX_TRANSFERS + 1).map { transfer(it, "1") })
        refused(listOf(transfer(1, "0")))
        refused(listOf(transfer(1, "-1")))
        refused(listOf(statutory("1.001")))
    }

    @Test
    fun `a transfer goes to a plain active equity account in the functional currency`() {
        listOf(
            general.copy(status = GlAccountStatus.INACTIVE),
            general.copy(usage = AccountUsage.HEADER),
            general.copy(currencyCode = "USD"),
            general.copy(accountClass = AccountClass.LIABILITY),
            general.copy(isControlAccount = true),
            general.copy(designation = GlAccountDesignation.RETAINED_EARNINGS),
            general.copy(designation = GlAccountDesignation.STATUTORY_RESERVE),
        ).forEach { bad -> refused(listOf(transfer(1, "1")), mapOf(general.id to bad)) }
    }

    @Test
    fun `a refusal names the line and no amount`() {
        val failure =
            assertFailsWith<InvalidOperationException> {
                require(listOf(statutory("1"), transfer(2, "-987654")))
            }

        assertEquals("2", failure.safeDetail.filter(Char::isDigit))
    }

    private fun assertMinimum(
        expected: String,
        surplus: String,
        percent: String,
    ) {
        val minimum =
            AppropriationPolicy.minimumTransfer(BigDecimal(surplus), BigDecimal(percent), 2)
        assertEquals(0, BigDecimal(expected).compareTo(minimum), "$surplus at $percent%: $minimum")
    }

    private fun require(
        lines: List<AppropriationLine>,
        overrides: Map<java.util.UUID, GlAccount> = emptyMap(),
    ) = AppropriationPolicy.requireLines(
        lines,
        mapOf(reserve.id to reserve, general.id to general) + overrides,
        "KES",
        2,
    )

    private fun refused(
        lines: List<AppropriationLine>,
        overrides: Map<java.util.UUID, GlAccount> = emptyMap(),
    ) {
        val failure =
            assertFailsWith<InvalidOperationException>("$lines") { require(lines, overrides) }
        assertEquals(PostingErrorCodes.APPROPRIATION_LINES_INVALID, failure.code)
    }

    private fun statutory(amount: String) =
        AppropriationLine(
            1,
            AppropriationLineKind.STATUTORY_RESERVE,
            reserve.id,
            BigDecimal(amount),
        )

    private fun transfer(
        number: Int,
        amount: String,
    ) = AppropriationLine(
        number,
        AppropriationLineKind.RESERVE_TRANSFER,
        general.id,
        BigDecimal(amount),
    )

    private fun account(designation: GlAccountDesignation? = null) =
        GlAccount(
            id = uuidV7(),
            organisationId = uuidV7(),
            code = AccountCode("3300"),
            name = "Reserve",
            accountClass = AccountClass.EQUITY,
            usage = AccountUsage.POSTABLE,
            status = GlAccountStatus.ACTIVE,
            currencyCode = "KES",
            designation = designation,
        )
}

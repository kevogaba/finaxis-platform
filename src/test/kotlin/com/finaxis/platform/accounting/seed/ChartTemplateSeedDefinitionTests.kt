package com.finaxis.platform.accounting.seed

import com.finaxis.platform.accounting.seed.ChartTemplateSeedV1.Account
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The shape rules of the seeded chart definition (#525), with no database. */
class ChartTemplateSeedDefinitionTests {
    @Test
    fun `each market's chart has its size, unique codes and five levels`() {
        assertEquals(TZ_SIZE, ChartTemplateSeedV1.accountsOf("TZ").size)
        assertEquals(KE_SIZE, ChartTemplateSeedV1.accountsOf("KE").size)
        MARKETS.forEach { market ->
            val accounts = ChartTemplateSeedV1.accountsOf(market)
            val byCode = accounts.associateBy { it.code }
            assertEquals(accounts.size, byCode.size, "$market: a code twice")
            accounts.forEach { account ->
                val depth = generateSequence(account) { a -> a.parent?.let(byCode::getValue) }
                if (account.usage == "POSTABLE") {
                    assertEquals(LEVELS, depth.count(), "$market ${account.code}")
                } else {
                    assertTrue(depth.count() < LEVELS, "$market ${account.code}")
                    assertTrue(accounts.any { it.parent == account.code }, account.code)
                }
                account.parent?.let(byCode::getValue)?.let { parent ->
                    assertEquals("HEADER", parent.usage, account.code)
                    assertEquals(parent.accountClass, account.accountClass, account.code)
                }
            }
        }
    }

    @Test
    fun `the Tanzanian chart holds exactly the listed codes, as posting accounts`() {
        val listed = LISTED_CODES.trim().split(Regex("\\s+")).toSet()
        assertEquals(LISTED, listed.size)
        val tanzanian = ChartTemplateSeedV1.accountsOf("TZ")
        val fromList = tanzanian.filter { it.source == "TCDC list" }
        assertEquals(listed, fromList.map { it.code }.toSet())
        assertTrue(fromList.all { it.usage == "POSTABLE" })
        val inferred = tanzanian.filter { it.usage == "POSTABLE" && it.source != "TCDC list" }
        assertEquals(INFERRED, inferred.map { it.code }.sorted())
        assertTrue(inferred.all { it.source.startsWith("inferred") })
        assertTrue(tanzanian.filter { it.usage == "HEADER" }.all { it.source == "inferred" })
    }

    @Test
    fun `each chart has one of each designation and control kind, and no suspense control`() {
        MARKETS.forEach { market ->
            val accounts = ChartTemplateSeedV1.accountsOf(market)
            assertEquals(DESIGNATIONS, accounts.mapNotNull { it.designation }.sorted(), market)
            assertEquals(CONTROLS, accounts.mapNotNull { it.control }.sorted(), market)
        }
    }

    @Test
    fun `every account satisfies the shape of its designation, control, watch and flags`() {
        val (headers, posting) = ChartTemplateSeedV1.accounts.partition { it.usage == "HEADER" }
        headers.forEach { account ->
            val where = "${account.market} ${account.code}"
            assertTrue(!account.manual && !account.monetary && !account.contra, where)
            val marks = listOfNotNull(account.control, account.designation, account.watch)
            assertTrue(marks.isEmpty(), where)
        }
        posting.forEach { account ->
            val where = "${account.market} ${account.code}"
            if (account.monetary) assertTrue(account.accountClass in BALANCE_SHEET, where)
            if (account.control != null) assertTrue(!account.manual, where)
            if (account.watch != null) assertTrue(account.accountClass in BALANCE_SHEET, where)
            account.designation?.let { assertDesignationShape(account, it) }
        }
    }

    @Test
    fun `only control accounts and engine designations refuse a manual journal`() {
        ChartTemplateSeedV1.accounts.filter { it.usage == "POSTABLE" }.forEach { account ->
            val engineOnly =
                account.control != null ||
                    account.designation.let { it != null && it != "FX_ROUNDING" }
            assertEquals(!engineOnly, account.manual, "${account.market} ${account.code}")
        }
    }

    private fun assertDesignationShape(
        account: Account,
        designation: String,
    ) {
        val where = "${account.market} ${account.code} $designation"
        assertNull(account.control, where)
        assertTrue(!account.contra, where)
        // Only the rounding account is booked by hand; #524 closes retained earnings too.
        assertEquals(designation == "FX_ROUNDING", account.manual, where)
        val expected =
            when (designation) {
                "RETAINED_EARNINGS", "STATUTORY_RESERVE" -> setOf("EQUITY")
                "INTER_BRANCH" -> setOf("ASSET", "LIABILITY")
                else -> setOf("INCOME", "EXPENSE")
            }
        assertTrue(account.accountClass in expected, where)
        if (designation == "INTER_BRANCH") {
            assertTrue(!account.monetary && account.watch == null, where)
        }
    }

    @Test
    fun `every balance sheet account names a line, and every line is named`() {
        val lines = ChartTemplateSeedV1.lines
        val cashFlow = lines.filter { it.scheme == "CASH_FLOW" }.map { it.code }.toSet()
        val equity = lines.filter { it.scheme == "EQUITY_COMPONENT" }.map { it.code }.toSet()
        assertEquals(CASH_FLOW_LINES, cashFlow.size)
        assertEquals(EQUITY_LINES, equity.size)
        assertEquals(lines.size, cashFlow.size + equity.size)
        MARKETS.forEach { market ->
            val accounts = ChartTemplateSeedV1.accountsOf(market)
            accounts.forEach { account ->
                val posting = account.usage == "POSTABLE"
                val onSheet = posting && account.accountClass in BALANCE_SHEET + "EQUITY"
                val onEquity = posting && account.accountClass == "EQUITY"
                assertEquals(onSheet, account.cashFlow != null, "$market ${account.code}")
                assertEquals(onEquity, account.equityComponent != null, account.code)
            }
            assertEquals(cashFlow, accounts.mapNotNull { it.cashFlow }.toSet(), market)
            assertEquals(equity, accounts.mapNotNull { it.equityComponent }.toSet(), market)
        }
    }

    @Test
    fun `every account and line is named in each language of its pack`() {
        ChartTemplateSeedV1.packs.forEach { pack ->
            ChartTemplateSeedV1.accountsOf(pack.market).forEach { account ->
                assertEquals(pack.languages.toSet(), account.names.keys, account.code)
                assertTrue(account.names.values.all { it.isNotBlank() && it.length <= MAX_NAME })
            }
            ChartTemplateSeedV1.lines.forEach { line ->
                val labels = ChartTemplateSeedV1.labels(pack, line)
                assertTrue(labels.values.all { it.isNotBlank() }, line.code)
            }
        }
    }

    private companion object {
        const val TZ_SIZE = 190
        const val KE_SIZE = 154
        const val LEVELS = 5
        const val LISTED = 83
        const val CASH_FLOW_LINES = 14
        const val EQUITY_LINES = 6
        const val MAX_NAME = 200
        val MARKETS = listOf("TZ", "KE")
        val BALANCE_SHEET = setOf("ASSET", "LIABILITY")
        val INFERRED =
            listOf(
                "100901",
                "100902",
                "100903",
                "100904",
                "101009",
                "200901",
                "300901",
                "300902",
                "400901",
                "400902",
                "400903",
                "400904",
                "500901",
            )
        val DESIGNATIONS =
            listOf(
                "FX_REALISED",
                "FX_REVALUATION",
                "FX_ROUNDING",
                "INTER_BRANCH",
                "RETAINED_EARNINGS",
                "STATUTORY_RESERVE",
            )
        val CONTROLS =
            listOf(
                "ACCRUED_INTEREST_PAYABLE",
                "ACCRUED_INTEREST_RECEIVABLE",
                "LOAN_PRINCIPAL",
                "SAVINGS_DEPOSITS",
                "SHARE_CAPITAL",
                "TELLER_CASH",
            )

        /** The 83 distinct codes of the unofficial Appendix 6 reference (April 2022). */
        const val LISTED_CODES = """
            100000 100001 100003 100004 100005 100007 100008 100010 100011 100012 100013
            100014 100015 100016 100017 100018 100019 100020 100021 100022 100023 101001
            101002 101003 101005 101006 101007 101008 102002 102003 102004 102005 102006
            102007 102008 102009 200000 200006 200014 200015 200016 200017 200018 200019
            200020 200021 200022 200023 200024 200025 201012 201013 300005 300006 300007
            300008 300009 300010 300011 300012 400003 400004 400005 400006 400007 400008
            400009 400011 402001 500000 500007 500008 500009 500010 500011 500012 500013
            500014 500015 500016 500017 501003 502000
            """
    }
}

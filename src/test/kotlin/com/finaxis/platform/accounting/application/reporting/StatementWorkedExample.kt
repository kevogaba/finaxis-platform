package com.finaxis.platform.accounting.application.reporting

import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.CashFlowSection
import java.math.BigDecimal
import java.util.UUID

/**
 * The worked example of #526 as balances and class movements, debit positive, for the policies.
 * The integration tests post the same journals.
 */
internal object StatementWorkedExample {
    enum class Account(
        val accountClass: AccountClass,
        val cashLine: String?,
        val equityLine: String? = null,
    ) {
        BANK(AccountClass.ASSET, "CASH_EQUIVALENTS"),
        USD_BANK(AccountClass.ASSET, "CASH_EQUIVALENTS"),
        LOANS(AccountClass.ASSET, "LOANS_TO_MEMBERS"),
        PROPERTY(AccountClass.ASSET, "PROPERTY_EQUIPMENT"),
        DEPRECIATION(AccountClass.ASSET, "DEPRECIATION"),
        DEPOSITS(AccountClass.LIABILITY, "MEMBER_DEPOSITS"),
        BORROWING(AccountClass.LIABILITY, "BORROWINGS"),
        SHARES(AccountClass.EQUITY, "SHARE_CAPITAL", "SHARE_CAPITAL"),
        GRANTS(AccountClass.EQUITY, "GRANTS_OTHER_CAPITAL", "GRANTS_DONATIONS"),
        CAPITAL(AccountClass.EQUITY, "GRANTS_OTHER_CAPITAL", "GRANTS_DONATIONS"),
        STATUTORY(AccountClass.EQUITY, "RESERVES_RETAINED", "STATUTORY_RESERVE"),
        RETAINED(AccountClass.EQUITY, "RESERVES_RETAINED", "RETAINED_EARNINGS"),
        INCOME(AccountClass.INCOME, null),
        FX_INCOME(AccountClass.INCOME, null),
        EXPENSE(AccountClass.EXPENSE, null),
        ;

        val id: UUID = UUID.nameUUIDFromBytes(name.toByteArray())
    }

    private val CASH_LINES =
        listOf(
            "CASH_EQUIVALENTS" to CashFlowSection.CASH,
            "DEPRECIATION" to CashFlowSection.OPERATING,
            "LOANS_TO_MEMBERS" to CashFlowSection.OPERATING,
            "MEMBER_DEPOSITS" to CashFlowSection.OPERATING,
            "PROPERTY_EQUIPMENT" to CashFlowSection.INVESTING,
            "BORROWINGS" to CashFlowSection.FINANCING,
            "SHARE_CAPITAL" to CashFlowSection.FINANCING,
            "GRANTS_OTHER_CAPITAL" to CashFlowSection.FINANCING,
            "RESERVES_RETAINED" to CashFlowSection.FINANCING,
        )

    private val EQUITY_LINES =
        listOf(
            "SHARE_CAPITAL",
            "GRANTS_DONATIONS",
            "STATUTORY_RESERVE",
            "RETAINED_EARNINGS",
        )

    val cashFlowLines =
        CASH_LINES.map { (code, section) -> StatementLine(lineId(code), code, code, section) }

    val equityLines = EQUITY_LINES.map { StatementLine(lineId("E$it"), it, it, null) }

    val cashFlowLineOf =
        Account.entries
            .mapNotNull { account -> account.cashLine?.let { account.id to lineId(it) } }
            .toMap()

    val equityLineOf =
        Account.entries
            .mapNotNull { account -> account.equityLine?.let { account.id to lineId("E$it") } }
            .toMap()

    val classes = Account.entries.associate { it.id to it.accountClass }

    val movements2027 =
        ledger(
            before = emptyMap(),
            after =
                amounts(
                    Account.BANK to 1450,
                    Account.USD_BANK to 1800,
                    Account.LOANS to 4700,
                    Account.PROPERTY to 800,
                    Account.DEPRECIATION to -160,
                    Account.DEPOSITS to -4000,
                    Account.BORROWING to -1200,
                    Account.SHARES to -1450,
                    Account.GRANTS to -500,
                    Account.RETAINED to -1440,
                ),
            MovementClass.OPENING to
                amounts(
                    Account.BANK to 1000,
                    Account.LOANS to 4000,
                    Account.PROPERTY to 600,
                    Account.DEPRECIATION to -100,
                    Account.DEPOSITS to -3500,
                    Account.SHARES to -1200,
                    Account.RETAINED to -750,
                    Account.EXPENSE to 50,
                    Account.INCOME to -100,
                ),
            MovementClass.CLOSING to
                amounts(
                    Account.INCOME to 1000,
                    Account.EXPENSE to -410,
                    Account.FX_INCOME to 100,
                    Account.RETAINED to -690,
                ),
            MovementClass.REVALUATION to
                amounts(
                    Account.USD_BANK to 300,
                    Account.BORROWING to -200,
                    Account.FX_INCOME to -100,
                ),
        )

    val movements2028 =
        ledger(
            before = movements2027.after,
            after =
                amounts(
                    Account.BANK to 1750,
                    Account.USD_BANK to 1800,
                    Account.LOANS to 4700,
                    Account.PROPERTY to 800,
                    Account.DEPRECIATION to -160,
                    Account.DEPOSITS to -3900,
                    Account.BORROWING to -1200,
                    Account.SHARES to -1450,
                    Account.GRANTS to -500,
                    Account.CAPITAL to -52,
                    Account.STATUTORY to -138,
                    Account.RETAINED to -1250,
                    Account.INCOME to -400,
                ),
            MovementClass.APPROPRIATION to
                amounts(
                    Account.RETAINED to 190,
                    Account.STATUTORY to -138,
                    Account.CAPITAL to -52,
                ),
        )

    private fun lineId(code: String): UUID = UUID.nameUUIDFromBytes("line-$code".toByteArray())

    private fun amounts(vararg pairs: Pair<Account, Int>): Map<UUID, BigDecimal> =
        pairs.associate { it.first.id to it.second.toBigDecimal() }

    private fun ledger(
        before: Map<UUID, BigDecimal>,
        after: Map<UUID, BigDecimal>,
        vararg classed: Pair<MovementClass, Map<UUID, BigDecimal>>,
    ) = WindowLedger(classes, before, after, classed.toMap())
}

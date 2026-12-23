package com.finaxis.platform.accounting

import com.finaxis.platform.TestMemberNumbers
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.ReportingLineFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.MEMBERSHIP_PERMISSION
import com.finaxis.platform.jooq.tables.references.PERMISSION
import com.finaxis.platform.jooq.tables.references.REPORTING_LINE
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.jooq.tables.references.USER_ORGANISATION_MEMBERSHIP
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * The worked example of #526 as committed journals: a tenant bound to the seeded Kenyan pack,
 * whose accounts are classified to the seeded reporting lines. Journals are written directly, so
 * their entry types and reversal links are exactly the ones the example states.
 */
class ClassifiedStatementFixture(
    private val dsl: DSLContext,
    private val ownerDsl: DSLContext,
    packCode: String = "KE-SASRA-NWDT",
) {
    val journals = JournalSchemaFixture(dsl)
    private val bindings = RegulatoryBindingTestSupport(dsl, ownerDsl)
    val packId: UUID =
        ownerDsl
            .fetchOne("SELECT id FROM public.regulatory_pack WHERE pack_code = ?", packCode)!!
            .get(0, UUID::class.java)

    /** A tenant, bound from 2026 and on business date 31-12-2028, and its reader. */
    class Books(
        val tenant: JournalSchemaFixture.Tenant,
        val actor: UUID,
    ) {
        val organisationId get() = tenant.organisationId
        val accounts = mutableMapOf<String, UUID>()
        val currencies = mutableMapOf<UUID, String>()

        fun id(name: String): UUID = accounts.getValue(name)
    }

    /** A tenant with no account of the example yet. */
    fun tenant(label: String): Books {
        val tenant = journals.createTenant(label)
        bindings.insertBusinessDate(tenant.organisationId, LocalDate.of(2028, 12, 31))
        bindings.insertBinding(
            tenant.organisationId,
            packId,
            "ACTIVE",
            effectiveFrom = LocalDate.of(2026, 1, 1),
        )
        return Books(tenant, reader(tenant.organisationId))
    }

    /** A tenant holding every account of the example, classified. */
    fun books(label: String): Books {
        val books = tenant(label)
        // The two accounts every fixture tenant has; no journal of the example moves them.
        classify(books, books.tenant.debitAccountId, "CASH_FLOW", "OTHER_ASSETS")
        classify(books, books.tenant.creditAccountId, "CASH_FLOW", "OTHER_LIABILITIES")
        account(books, Account("bank", "1100", "ASSET", "CASH_EQUIVALENTS"))
        account(books, Account("usdBank", "1110", "ASSET", "CASH_EQUIVALENTS", currency = "USD"))
        account(books, Account("loans", "1200", "ASSET", "LOANS_TO_MEMBERS"))
        account(books, Account("property", "1300", "ASSET", "PROPERTY_EQUIPMENT"))
        account(books, Account("depreciation", "1310", "ASSET", "DEPRECIATION"))
        account(books, Account("interBranch", "1400", "ASSET", "INTER_BRANCH"))
        account(books, Account("deposits", "2100", "LIABILITY", "MEMBER_DEPOSITS"))
        account(books, Account("borrowing", "2200", "LIABILITY", "BORROWINGS", currency = "USD"))
        account(books, Account("shares", "3100", "EQUITY", "SHARE_CAPITAL", "SHARE_CAPITAL"))
        account(
            books,
            Account("grants", "3200", "EQUITY", "GRANTS_OTHER_CAPITAL", "GRANTS_DONATIONS"),
        )
        account(
            books,
            Account("capital", "3210", "EQUITY", "GRANTS_OTHER_CAPITAL", "GRANTS_DONATIONS"),
        )
        account(
            books,
            Account("statutory", "3300", "EQUITY", "RESERVES_RETAINED", "STATUTORY_RESERVE"),
        )
        account(
            books,
            Account("retained", "3400", "EQUITY", "RESERVES_RETAINED", "RETAINED_EARNINGS"),
        )
        account(books, Account("income", "4100", "INCOME"))
        account(books, Account("fxIncome", "4200", "INCOME"))
        account(books, Account("expense", "5100", "EXPENSE"))
        return books
    }

    /** An account of the example: its class, currency and the lines it is classified to. */
    data class Account(
        val name: String,
        val code: String,
        val accountClass: String,
        val cashLine: String? = null,
        val equityLine: String? = null,
        val currency: String = "KES",
    )

    fun account(
        books: Books,
        account: Account,
    ): UUID {
        val id =
            journals.insertAccount(
                books.organisationId,
                account.code,
                account.accountClass,
                account.currency,
            )
        books.accounts[account.name] = id
        books.currencies[id] = account.currency
        account.cashLine?.let { classify(books, id, "CASH_FLOW", it) }
        account.equityLine?.let { classify(books, id, "EQUITY_COMPONENT", it) }
        return id
    }

    fun classify(
        books: Books,
        accountId: UUID,
        scheme: String,
        lineCode: String,
    ) = ReportingLineFixture.classification(
        dsl,
        books.organisationId,
        accountId,
        lineId(scheme, lineCode),
        scheme to scheme,
    )

    fun lineId(
        scheme: String,
        lineCode: String,
    ): UUID =
        ownerDsl
            .select(REPORTING_LINE.ID)
            .from(REPORTING_LINE)
            .where(REPORTING_LINE.PACK_ID.eq(packId))
            .and(REPORTING_LINE.SCHEME.eq(scheme))
            .and(REPORTING_LINE.LINE_CODE.eq(lineCode))
            .fetchOne(REPORTING_LINE.ID)!!

    /** One line of a journal: an account and its signed functional amount, debit positive. */
    data class Line(
        val account: String,
        val signed: Int,
    )

    /**
     * Commits one journal. A foreign line is written at rate 100, and at no own-currency amount
     * in a revaluation or the reversal of one.
     */
    fun post(
        books: Books,
        date: String,
        lines: List<Line>,
        entryType: String = "STANDARD",
    ): UUID = write(books, Journal(date, lines, entryType))

    /**
     * A committed journal as [write] takes it; a null branch is the tenant's own, unless
     * [headOffice] makes the journal and its lines branchless.
     */
    data class Journal(
        val date: String,
        val lines: List<Line>,
        val entryType: String = "STANDARD",
        val reverses: UUID? = null,
        val branchId: UUID? = null,
        val revalues: Boolean = entryType == "REVALUATION",
        val headOffice: Boolean = false,
    )

    fun write(
        books: Books,
        journalOf: Journal,
    ): UUID {
        val lines = journalOf.lines
        val branchId =
            if (journalOf.headOffice) null else journalOf.branchId ?: books.tenant.branchId
        val day = LocalDate.parse(journalOf.date)
        val debits = lines.filter { it.signed > 0 }.sumOf { it.signed }.toBigDecimal()
        return journals.inTransaction { journal ->
            val entry =
                journal.insertJournalEntry(
                    books.tenant,
                    entryType = journalOf.entryType,
                    reversesJournalEntryId = journalOf.reverses,
                    totalDebit = debits,
                    totalCredit = debits,
                    lineCount = lines.size,
                    branchId = branchId,
                    businessDate = day,
                    postingDate = day,
                )
            lines.forEachIndexed { index, line ->
                val account = books.id(line.account)
                val currency = books.currencies.getValue(account)
                val functional = BigDecimal(line.signed).abs()
                val foreign = currency != "KES"
                val rate = if (foreign) RATE else BigDecimal.ONE
                journal.insertJournalLine(
                    books.tenant,
                    entry,
                    lineNumber = index + 1,
                    glAccountId = account,
                    direction = if (line.signed > 0) "DEBIT" else "CREDIT",
                    amount =
                        when {
                            !foreign -> functional
                            journalOf.revalues -> BigDecimal.ZERO
                            else -> functional.divide(RATE)
                        },
                    functionalAmount = functional,
                    exchangeRate = rate,
                    currencyCode = currency,
                    postingDate = day,
                    branchId = branchId,
                )
            }
            entry
        }
    }

    /** Commits the reversal of [original], whose lines were [lines]. */
    fun reverse(
        books: Books,
        date: String,
        original: UUID,
        lines: List<Line>,
        revalues: Boolean = false,
    ): UUID =
        write(
            books,
            Journal(
                date,
                lines.map { it.copy(signed = -it.signed) },
                "REVERSAL",
                reverses = original,
                revalues = revalues,
            ),
        )

    /**
     * Two branches and the head office, each opening, earning, revaluing and closing in 2028; the
     * head office also appropriates 50. Returns the branches: the tenant's own and a second one.
     */
    fun branchedExample(books: Books): Pair<UUID, UUID> {
        val first = books.tenant.branchId
        val second = journals.insertBranch(books.organisationId, "B-2")

        fun year(
            branchId: UUID?,
            opened: Int,
            earned: Int,
            revalued: Int,
        ) {
            fun write(
                date: String,
                entryType: String,
                vararg lines: Line,
            ) = write(
                books,
                Journal(
                    date,
                    lines.toList(),
                    entryType,
                    branchId = branchId,
                    headOffice = branchId == null,
                ),
            )
            write("2028-01-01", "OPENING", Line("bank", opened), Line("retained", -opened))
            write("2028-03-01", "STANDARD", Line("bank", earned), Line("income", -earned))
            write(
                "2028-06-30",
                "REVALUATION",
                Line("usdBank", revalued),
                Line("fxIncome", -revalued),
            )
            write(
                "2028-12-31",
                "CLOSING",
                Line("income", earned),
                Line("fxIncome", revalued),
                Line("retained", -(earned + revalued)),
            )
        }
        year(first, opened = 1000, earned = 100, revalued = 10)
        year(second, opened = 2000, earned = 900, revalued = 30)
        year(null, opened = 400, earned = 7, revalued = 5)
        write(
            books,
            Journal(
                "2028-12-31",
                listOf(Line("retained", 50), Line("statutory", -50)),
                "APPROPRIATION",
                headOffice = true,
            ),
        )
        return first to second
    }

    /** The journals of the worked example, in the order stated. */
    fun workedExample(books: Books) {
        openingBatch(books, "2027-01-31")
        val opening = openingLines(bank = 900, retained = -650)
        val first = post(books, "2027-01-31", opening, "OPENING")
        reverse(books, "2027-01-31", first, opening)
        post(books, "2027-01-31", openingLines(bank = 1000, retained = -750), "OPENING")
        post(
            books,
            "2027-03-01",
            listOf(
                Line("bank", 900),
                Line("income", -900),
            ),
        )
        transfer(books, "2027-03-01", "expense", "bank", 300)
        transfer(books, "2027-03-01", "expense", "depreciation", 60)
        transfer(books, "2027-03-01", "loans", "bank", 700)
        transfer(books, "2027-03-01", "bank", "deposits", 500)
        transfer(books, "2027-03-01", "property", "bank", 200)
        transfer(books, "2027-03-01", "bank", "shares", 250)
        transfer(books, "2027-03-01", "usdBank", "borrowing", 1000)
        transfer(books, "2027-03-01", "usdBank", "grants", 500)
        val midYear = revaluation(150, -100, -50)
        val revalued = post(books, "2027-06-30", midYear, "REVALUATION")
        reverse(books, "2027-07-01", revalued, midYear, revalues = true)
        post(books, "2027-12-31", revaluation(300, -200, -100), "REVALUATION")
        post(
            books,
            "2027-12-31",
            listOf(
                Line("income", 1000),
                Line("expense", -410),
                Line("fxIncome", 100),
                Line("retained", -690),
            ),
            "CLOSING",
        )
        val appropriation =
            listOf(Line("retained", 190), Line("statutory", -138), Line("capital", -52))
        val appropriated = post(books, "2028-03-01", appropriation, "APPROPRIATION")
        reverse(books, "2028-03-02", appropriated, appropriation)
        post(books, "2028-03-03", appropriation, "APPROPRIATION")
        transfer(books, "2028-04-01", "bank", "income", 400)
        transfer(books, "2028-04-01", "deposits", "bank", 100)
    }

    /** A posted opening batch dated [date], written as the owner: the books' start. */
    fun openingBatch(
        books: Books,
        date: String,
    ) {
        val maker = uuidV7()
        ownerDsl.execute(
            "INSERT INTO public.opening_balance_batch (organisation_id, opening_date, " +
                "functional_currency_code, status, submitted_by, submitted_at, decided_by, " +
                "decided_at, posting_request_id, created_at, created_by, updated_at) " +
                "VALUES (?, ?::date, 'KES', 'POSTED', ?, now(), ?, now(), ?, now(), ?, now())",
            books.organisationId,
            date,
            maker,
            uuidV7(),
            journals.insertPostingRequest(books.organisationId),
            maker,
        )
    }

    /** A balanced two-line journal: [debit] is debited and [credit] credited. */
    fun transfer(
        books: Books,
        date: String,
        debit: String,
        credit: String,
        amount: Int,
    ) = post(books, date, listOf(Line(debit, amount), Line(credit, -amount)))

    fun revaluation(
        bank: Int,
        borrowing: Int,
        income: Int,
    ) = listOf(Line("usdBank", bank), Line("borrowing", borrowing), Line("fxIncome", income))

    private fun openingLines(
        bank: Int,
        retained: Int,
    ) = listOf(
        Line("bank", bank),
        Line("loans", 4000),
        Line("property", 600),
        Line("depreciation", -100),
        Line("deposits", -3500),
        Line("shares", -1200),
        Line("retained", retained),
        Line("expense", 50),
        Line("income", -100),
    )

    /** An active member of the tenant holding `accounting_report.view`. */
    private fun reader(organisationId: UUID): UUID {
        val now = OffsetDateTime.now()
        val suffix = UUID.randomUUID().toString()
        val userId =
            dsl
                .insertInto(USER_ACCOUNT)
                .set(USER_ACCOUNT.USERNAME, "classified.$suffix")
                .set(USER_ACCOUNT.EMAIL, "classified.$suffix@finaxis.test")
                .set(USER_ACCOUNT.DISPLAY_NAME, "Classified statements reader")
                .set(USER_ACCOUNT.STATUS, "ACTIVE")
                .set(USER_ACCOUNT.CREATED_AT, now)
                .set(USER_ACCOUNT.UPDATED_AT, now)
                .returning(USER_ACCOUNT.ID)
                .fetchOne()!!
                .id!!
        val membershipId =
            dsl
                .insertInto(USER_ORGANISATION_MEMBERSHIP)
                .set(USER_ORGANISATION_MEMBERSHIP.ORGANISATION_ID, organisationId)
                .set(USER_ORGANISATION_MEMBERSHIP.USER_ID, userId)
                .set(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_STATUS, "ACTIVE")
                .set(
                    USER_ORGANISATION_MEMBERSHIP.MEMBER_NUMBER,
                    TestMemberNumbers.next(dsl, organisationId),
                ).set(USER_ORGANISATION_MEMBERSHIP.MEMBERSHIP_TYPE, "STAFF")
                .set(USER_ORGANISATION_MEMBERSHIP.JOINED_AT, now)
                .set(USER_ORGANISATION_MEMBERSHIP.CREATED_AT, now)
                .set(USER_ORGANISATION_MEMBERSHIP.UPDATED_AT, now)
                .returning(USER_ORGANISATION_MEMBERSHIP.ID)
                .fetchOne()!!
                .id!!
        val permissionId =
            dsl
                .select(PERMISSION.ID)
                .from(PERMISSION)
                .where(PERMISSION.PERMISSION_CODE.eq(AccountingPermissions.ACCOUNTING_REPORT_VIEW))
                .fetchOne(PERMISSION.ID)!!
        dsl
            .insertInto(MEMBERSHIP_PERMISSION)
            .set(MEMBERSHIP_PERMISSION.ORGANISATION_ID, organisationId)
            .set(MEMBERSHIP_PERMISSION.MEMBERSHIP_ID, membershipId)
            .set(MEMBERSHIP_PERMISSION.PERMISSION_ID, permissionId)
            .set(MEMBERSHIP_PERMISSION.EFFECT, "ALLOW")
            .set(MEMBERSHIP_PERMISSION.GRANTED_AT, now)
            .set(MEMBERSHIP_PERMISSION.CREATED_AT, now)
            .set(MEMBERSHIP_PERMISSION.UPDATED_AT, now)
            .execute()
        return userId
    }

    private companion object {
        val RATE = BigDecimal(100)
    }
}

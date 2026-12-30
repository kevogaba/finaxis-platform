package com.finaxis.platform.deposits

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.deposits.DepositAccountFixture.Society
import com.finaxis.platform.deposits.application.declaration.DeclareYearCommand
import com.finaxis.platform.deposits.application.declaration.DeclaredInterestRunner
import com.finaxis.platform.deposits.application.declaration.InterestComputation
import com.finaxis.platform.deposits.application.declaration.InterestDeclaration
import com.finaxis.platform.deposits.application.declaration.InterestDeclarationDecisions
import com.finaxis.platform.deposits.application.declaration.InterestDeclarationService
import com.finaxis.platform.deposits.application.declaration.InterestPaymentRunner
import com.finaxis.platform.deposits.application.declaration.InterestPaymentService
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositPermissions
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import com.finaxis.platform.jooq.tables.references.REBATE_DECLARATION
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK_VERSION
import com.finaxis.platform.jooq.tables.references.STORED_OBJECT
import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION
import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION_LINE
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * A society whose fiscal year is over, and the acts that declare, post and pay its interest (#593).
 * The jobs are run by hand, as the worker would run them.
 */
internal class DeclaredInterestFixture(
    private val context: ApplicationContext,
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    /** The society, its members and their deposits. */
    val deposits = DepositAccountFixture(context, dsl, database)

    /** A society, the person who declares its interest and the one who decides. */
    data class Books(
        val society: Society,
        val preparer: UUID,
        val approver: UUID,
    ) {
        val id: UUID = society.id
        val maker = DepositActor(preparer, id)
        val checker = DepositActor(approver, id)
    }

    /** A society whose by-laws say [bylaws] about the interest, before any money came in. */
    fun books(
        interestTax: String? = "15",
        bylaws: Map<String, Any> = mapOf(BASIS to "YEAR_END_BALANCE"),
    ): Books {
        val society = deposits.society(interestTax = interestTax)
        deposits.products.approveBylaws(society.tenant, monthly = null, more = bylaws)
        return Books(
            society,
            preparer = deposits.officer(society.id, DepositPermissions.BOSA_INTEREST_PREPARE),
            approver =
                deposits.officer(
                    society.id,
                    DepositPermissions.BOSA_INTEREST_APPROVE,
                    "journal.reverse",
                ),
        )
    }

    /** Moves [society] to [AFTER_YEAR], with the last period of its year and that day's open. */
    fun endYear(society: Society) {
        val year = yearOf(society)
        period(society, year, YEAR_END)
        val now = OffsetDateTime.now()
        val next =
            dsl
                .insertInto(ACCOUNTING_FISCAL_YEAR)
                .set(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID, society.id)
                .set(ACCOUNTING_FISCAL_YEAR.YEAR_CODE, "FY${AFTER_YEAR.year}")
                .set(ACCOUNTING_FISCAL_YEAR.YEAR_NAME, "Financial year ${AFTER_YEAR.year}")
                .set(ACCOUNTING_FISCAL_YEAR.START_DATE, YEAR_END.plusDays(1))
                .set(ACCOUNTING_FISCAL_YEAR.END_DATE, YEAR_END.plusYears(1))
                .set(ACCOUNTING_FISCAL_YEAR.CREATED_AT, now)
                .set(ACCOUNTING_FISCAL_YEAR.UPDATED_AT, now)
                .returning(ACCOUNTING_FISCAL_YEAR.ID)
                .fetchSingle()
                .id!!
        period(society, next, AFTER_YEAR)
        deposits.moveTo(society, AFTER_YEAR)
    }

    /** Closes every period of the year that [YEAR_END] ends, which is what closes the year. */
    fun closeYear(society: Society) {
        val year = yearOf(society)
        val held = ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID.eq(year)
        val periods = dsl.fetch(ACCOUNTING_FISCAL_PERIOD, held).map { it.periodNumber!! }
        (1..YEAR_END.monthValue)
            .filterNot { it in periods }
            .forEach { period(society, year, YEAR_END.withDayOfMonth(1).withMonth(it)) }
        dsl
            .update(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.STATUS, "CLOSED")
            .where(held)
            .execute()
    }

    private fun period(
        society: Society,
        year: UUID,
        day: LocalDate,
    ) {
        val now = OffsetDateTime.now()
        dsl
            .insertInto(ACCOUNTING_FISCAL_PERIOD)
            .set(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID, society.id)
            .set(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID, year)
            .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NUMBER, day.monthValue)
            .set(ACCOUNTING_FISCAL_PERIOD.PERIOD_NAME, "Period ${day.monthValue}")
            .set(ACCOUNTING_FISCAL_PERIOD.START_DATE, day.withDayOfMonth(1))
            .set(ACCOUNTING_FISCAL_PERIOD.END_DATE, day.withDayOfMonth(day.lengthOfMonth()))
            .set(ACCOUNTING_FISCAL_PERIOD.STATUS, "OPEN")
            .set(ACCOUNTING_FISCAL_PERIOD.CREATED_AT, now)
            .set(ACCOUNTING_FISCAL_PERIOD.UPDATED_AT, now)
            .execute()
    }

    /** The fiscal year that [YEAR_END] ends. */
    fun yearOf(society: Society): UUID =
        dsl
            .select(ACCOUNTING_FISCAL_YEAR.ID)
            .from(ACCOUNTING_FISCAL_YEAR)
            .where(ACCOUNTING_FISCAL_YEAR.ORGANISATION_ID.eq(society.id))
            .and(ACCOUNTING_FISCAL_YEAR.END_DATE.eq(YEAR_END))
            .fetchSingle()
            .value1()!!

    /** Declares [rate] for the year, without working out what accounts get. */
    fun declare(
        books: Books,
        rate: String = "10",
        appropriation: UUID? = null,
        product: UUID = books.society.bosa,
    ): InterestDeclaration =
        withRequestContext {
            bean<InterestDeclarationService>().declareYear(
                books.maker,
                BosaPolicy,
                DeclareYearCommand(
                    product,
                    BigDecimal(rate),
                    yearOf(books.society),
                    appropriation,
                ),
            )
        }

    /** Runs the job that works out what accounts get. */
    fun compute(declaration: InterestDeclaration) =
        bean<InterestComputation>().compute(declaration.organisationId, declaration.id)

    /** A declaration of [rate] whose shares are worked out. */
    fun pending(
        books: Books,
        rate: String = "10",
        appropriation: UUID? = null,
        product: UUID = books.society.bosa,
    ): InterestDeclaration = declare(books, rate, appropriation, product).also(::compute)

    /** The second person approves [id]. */
    fun approve(
        books: Books,
        id: UUID,
    ): InterestDeclaration =
        withRequestContext {
            bean<InterestDeclarationDecisions>().approve(books.checker, id)
        }

    /** Runs the job that posts [id]. */
    fun post(
        books: Books,
        id: UUID,
    ) = bean<DeclaredInterestRunner>().post(books.id, id)

    /** Interest of [rate] that is approved and in the ledger. */
    fun posted(
        books: Books,
        rate: String = "10",
        appropriation: UUID? = null,
    ): UUID {
        val id = pending(books, rate, appropriation).id
        approve(books, id)
        post(books, id)
        return id
    }

    /** Asks for the payment of [id], which has its minute, and runs the job. */
    fun pay(
        books: Books,
        id: UUID,
    ) {
        attachMinute(books, id)
        withRequestContext { bean<InterestPaymentService>().request(books.checker, id) }
        runPayment(books, id)
    }

    /** Runs the job that pays [id]. */
    fun runPayment(
        books: Books,
        id: UUID,
    ) = bean<InterestPaymentRunner>().run(books.id, id, books.approver)

    /** Names a stored file as the minute of [id], as an upload would. */
    fun attachMinute(
        books: Books,
        id: UUID,
    ) {
        val now = OffsetDateTime.now()
        val minute =
            dsl
                .insertInto(STORED_OBJECT)
                .set(STORED_OBJECT.ORGANISATION_ID, books.id)
                .set(STORED_OBJECT.STORAGE_KEY, uuidV7().toString())
                .set(STORED_OBJECT.CONTENT_TYPE, "application/pdf")
                .set(STORED_OBJECT.SIZE_BYTES, 1L)
                .set(STORED_OBJECT.SHA256, ByteArray(SHA256_BYTES))
                .set(STORED_OBJECT.OBJECT_KEY_ENC, "not-read")
                .set(STORED_OBJECT.ENCRYPTION_FORMAT, "AES-256-GCM.v1")
                .set(STORED_OBJECT.STATUS, "STORED")
                .set(STORED_OBJECT.CREATED_AT, now)
                .set(STORED_OBJECT.UPDATED_AT, now)
                .returning(STORED_OBJECT.ID)
                .fetchSingle()
                .id!!
        dsl
            .update(REBATE_DECLARATION)
            .set(REBATE_DECLARATION.MEETING_DOCUMENT_ID, minute)
            .where(REBATE_DECLARATION.ID.eq(id))
            .execute()
    }

    /**
     * The appropriation of the year's surplus, `POSTED` under a posting of the society (there has
     * to be one), with [amount] set aside for this interest, or nothing when it is null.
     */
    fun appropriation(
        books: Books,
        amount: String? = "1000",
        account: AccountRole = AccountRole.DEPOSIT_INTEREST_RESERVE,
    ): UUID {
        val now = OffsetDateTime.now()
        val tenant = books.society.tenant
        val id =
            dsl
                .insertInto(SURPLUS_APPROPRIATION)
                .set(SURPLUS_APPROPRIATION.ORGANISATION_ID, books.id)
                .set(SURPLUS_APPROPRIATION.YEAR_END_DATE, YEAR_END)
                .set(SURPLUS_APPROPRIATION.AGM_DATE, AFTER_YEAR)
                .set(SURPLUS_APPROPRIATION.POSTING_DATE, AFTER_YEAR)
                .set(SURPLUS_APPROPRIATION.SURPLUS_SOURCE, "DECLARED")
                .set(SURPLUS_APPROPRIATION.NET_SURPLUS, BigDecimal("5000"))
                .set(SURPLUS_APPROPRIATION.FUNCTIONAL_CURRENCY_CODE, "KES")
                .set(SURPLUS_APPROPRIATION.MINIMUM_PERCENT, BigDecimal.ZERO)
                .set(SURPLUS_APPROPRIATION.PACK_VERSION_ID, packVersion(books.society))
                .set(SURPLUS_APPROPRIATION.POSTING_REQUEST_ID, anyPosting(books.society))
                .set(SURPLUS_APPROPRIATION.STATUS, "POSTED")
                .set(SURPLUS_APPROPRIATION.SUBMITTED_BY, tenant.maker)
                .set(SURPLUS_APPROPRIATION.SUBMITTED_AT, now)
                .set(SURPLUS_APPROPRIATION.DECIDED_BY, tenant.checker)
                .set(SURPLUS_APPROPRIATION.DECIDED_AT, now)
                .set(SURPLUS_APPROPRIATION.CREATED_AT, now)
                .set(SURPLUS_APPROPRIATION.CREATED_BY, tenant.maker)
                .set(SURPLUS_APPROPRIATION.UPDATED_AT, now)
                .returning(SURPLUS_APPROPRIATION.ID)
                .fetchSingle()
                .id!!
        val kinds = listOfNotNull("RESERVE_TRANSFER" to "100", amount?.let { INTEREST_LINE to it })
        val line = SURPLUS_APPROPRIATION_LINE
        kinds.forEachIndexed { index, (kind, set) ->
            dsl
                .insertInto(line)
                .set(line.ORGANISATION_ID, books.id)
                .set(line.APPROPRIATION_ID, id)
                .set(line.LINE_NUMBER, index + 1)
                .set(line.KIND, kind)
                .set(line.GL_ACCOUNT_ID, tenant.accounts[account])
                .set(line.AMOUNT, BigDecimal(set))
                .set(line.CREATED_AT, now)
                .set(line.UPDATED_AT, now)
                .execute()
        }
        return id
    }

    private fun anyPosting(society: Society): UUID =
        dsl
            .select(POSTING_REQUEST.ID)
            .from(POSTING_REQUEST)
            .where(POSTING_REQUEST.ORGANISATION_ID.eq(society.id))
            .limit(1)
            .fetchSingle()
            .value1()!!

    private fun packVersion(society: Society): UUID =
        dsl
            .select(REGULATORY_PACK_VERSION.ID)
            .from(REGULATORY_PACK_VERSION)
            .where(REGULATORY_PACK_VERSION.PACK_ID.eq(society.tenant.pack.id))
            .limit(1)
            .fetchSingle()
            .value1()!!

    private inline fun <reified T : Any> bean(): T = context.getBean(T::class.java)

    companion object {
        /** The last day of the year whose interest is declared. */
        val YEAR_END: LocalDate = LocalDate.of(2093, 12, 31)

        /** The business date once that year is over. */
        val AFTER_YEAR: LocalDate = LocalDate.of(2094, 3, 15)

        /** The by-law keys of the interest. */
        const val BASIS = "deposit_interest_basis"
        const val SOURCE = "deposit_interest_source"
        const val ROUTE = "deposit_interest_default_route"
        private const val INTEREST_LINE = "DEPOSIT_INTEREST"
        private const val SHA256_BYTES = 32
    }
}

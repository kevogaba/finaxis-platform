package com.finaxis.platform.shares

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.DIVIDEND_DECLARATION
import com.finaxis.platform.jooq.tables.references.POSTING_REQUEST
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK_VERSION
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.STORED_OBJECT
import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION
import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION_LINE
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.ShareProductFixture.PackFlags
import com.finaxis.platform.shares.adapter.outbound.jobrunr.ComputeDividendJobRequest
import com.finaxis.platform.shares.adapter.outbound.jobrunr.ComputeDividendJobRequestHandler
import com.finaxis.platform.shares.adapter.outbound.jobrunr.PayDividendOutJobRequest
import com.finaxis.platform.shares.adapter.outbound.jobrunr.PayDividendOutJobRequestHandler
import com.finaxis.platform.shares.adapter.outbound.jobrunr.PostDividendJobRequest
import com.finaxis.platform.shares.adapter.outbound.jobrunr.PostDividendJobRequestHandler
import com.finaxis.platform.shares.domain.SharePermissions
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * A society with money set aside for a dividend of 2092 (#559), the year before its business date.
 * What members held in that year, and the posted appropriation, are planted as rows: the ledger of
 * the closed year is not what a dividend reads.
 */
internal class DividendFixture(
    context: ApplicationContext,
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    /** The society, its members and its officers. */
    val shares = ShareAccountFixture(context, dsl, database)
    private val job = context.getBean(ComputeDividendJobRequestHandler::class.java)

    private val payout = context.getBean(PayDividendOutJobRequestHandler::class.java)

    private val posting = context.getBean(PostDividendJobRequestHandler::class.java)

    /** A society whose by-laws share out on [basis] to [eligibility]; the pack allows [allowed]. */
    fun society(
        basis: String? = "YEAR_END_BALANCE",
        eligibility: String? = "HOLDER_AT_YEAR_END",
        allowed: String? = """["YEAR_END_BALANCE","WEIGHTED_AVERAGE"]""",
        flags: PackFlags = PackFlags(dividendNeedsRegulator = false, dividendTax = "0"),
        bylaws: Map<String, Any> = emptyMap(),
    ): Society =
        shares.society(
            flags.copy(maxOwnership = "100", dividendBases = allowed),
            bylaws =
                listOf("dividend_basis" to basis, "dividend_eligibility" to eligibility)
                    .mapNotNull { (key, value) -> value?.let { key to it } }
                    .toMap() + bylaws,
        )

    /** A person who may prepare a dividend of [society]. */
    fun preparer(society: Society): UUID =
        shares.officer(society.id, SharePermissions.DIVIDEND_PREPARE)

    /** A person who may approve a dividend of [society] and reverse one, in the ledger too. */
    fun checker(society: Society): UUID =
        shares.officer(society.id, SharePermissions.DIVIDEND_APPROVE, "journal.reverse")

    /** A person who may do both. */
    fun soleOfficer(society: Society): UUID =
        shares.officer(
            society.id,
            SharePermissions.DIVIDEND_PREPARE,
            SharePermissions.DIVIDEND_APPROVE,
            "journal.reverse",
        )

    /** Member [number]'s account of [product], which holds what [movements] add up to. */
    fun holder(
        society: Society,
        number: String,
        vararg movements: Pair<LocalDate, String>,
        product: UUID = society.product,
    ): UUID {
        val member = shares.member(society, number)
        shares.contribute(society, member, movements.first().second, product = product)
        shares.paidSince(member, movements.first().first)
        val account =
            dsl
                .select(SHARE_ACCOUNT.ID)
                .from(SHARE_ACCOUNT)
                .where(SHARE_ACCOUNT.MEMBER_ID.eq(member))
                .fetchSingle()
                .value1()!!
        movements.drop(1).forEach { (day, amount) -> move(society, account, day, amount) }
        return account
    }

    /** Plants a movement of [amount] on [account], valued [day]. */
    fun move(
        society: Society,
        account: UUID,
        day: LocalDate,
        amount: String,
        type: String = if (amount.startsWith("-")) "TRANSFER_OUT" else "CONTRIBUTION",
    ) {
        val journal =
            dsl
                .select(SHARE_MOVEMENT.JOURNAL_ENTRY_ID)
                .from(SHARE_MOVEMENT)
                .where(SHARE_MOVEMENT.SHARE_ACCOUNT_ID.eq(account))
                .limit(1)
                .fetchSingle()
                .value1()
        dsl
            .insertInto(SHARE_MOVEMENT)
            .set(SHARE_MOVEMENT.ORGANISATION_ID, society.id)
            .set(SHARE_MOVEMENT.SHARE_ACCOUNT_ID, account)
            .set(SHARE_MOVEMENT.MOVEMENT_TYPE, type)
            .set(SHARE_MOVEMENT.AMOUNT, BigDecimal(amount))
            .set(SHARE_MOVEMENT.VALUE_DATE, day)
            .set(SHARE_MOVEMENT.SOURCE_REFERENCE, "planted-${uuidV7()}")
            .set(SHARE_MOVEMENT.JOURNAL_ENTRY_ID, journal)
            .set(SHARE_MOVEMENT.CREATED_AT, OffsetDateTime.now())
            .execute()
    }

    /**
     * The appropriation of 2092's surplus, `POSTED` under a posting of [society] (there has to be
     * one), with [dividend] set aside, or nothing for one when it is null.
     */
    fun appropriation(
        society: Society,
        dividend: String? = "1000",
        yearEnd: LocalDate = YEAR_END,
        reserve: AccountRole = AccountRole.DIVIDEND_RESERVE,
    ): UUID {
        val now = OffsetDateTime.now()
        val (maker, checker) = society.tenant.maker to society.tenant.checker
        val id =
            dsl
                .insertInto(SURPLUS_APPROPRIATION)
                .set(SURPLUS_APPROPRIATION.ORGANISATION_ID, society.id)
                .set(SURPLUS_APPROPRIATION.YEAR_END_DATE, yearEnd)
                .set(SURPLUS_APPROPRIATION.AGM_DATE, yearEnd.plusMonths(3))
                .set(SURPLUS_APPROPRIATION.POSTING_DATE, yearEnd.plusMonths(3))
                .set(SURPLUS_APPROPRIATION.SURPLUS_SOURCE, "DECLARED")
                .set(SURPLUS_APPROPRIATION.NET_SURPLUS, BigDecimal("5000"))
                .set(SURPLUS_APPROPRIATION.FUNCTIONAL_CURRENCY_CODE, "KES")
                .set(SURPLUS_APPROPRIATION.MINIMUM_PERCENT, BigDecimal.ZERO)
                .set(SURPLUS_APPROPRIATION.PACK_VERSION_ID, packVersion(society))
                .set(SURPLUS_APPROPRIATION.POSTING_REQUEST_ID, anyPosting(society))
                .set(SURPLUS_APPROPRIATION.STATUS, "POSTED")
                .set(SURPLUS_APPROPRIATION.SUBMITTED_BY, maker)
                .set(SURPLUS_APPROPRIATION.SUBMITTED_AT, now)
                .set(SURPLUS_APPROPRIATION.DECIDED_BY, checker)
                .set(SURPLUS_APPROPRIATION.DECIDED_AT, now)
                .set(SURPLUS_APPROPRIATION.CREATED_AT, now)
                .set(SURPLUS_APPROPRIATION.CREATED_BY, maker)
                .set(SURPLUS_APPROPRIATION.UPDATED_AT, now)
                .returning(SURPLUS_APPROPRIATION.ID)
                .fetchSingle()
                .id!!
        line(society, id, 1, "RESERVE_TRANSFER", "100", reserve)
        dividend?.let { line(society, id, 2, "DIVIDEND", it, reserve) }
        return id
    }

    @Suppress("LongParameterList") // What one line holds.
    private fun line(
        society: Society,
        appropriation: UUID,
        number: Int,
        kind: String,
        amount: String,
        account: AccountRole,
    ) {
        val now = OffsetDateTime.now()
        val line = SURPLUS_APPROPRIATION_LINE
        dsl
            .insertInto(line)
            .set(line.ORGANISATION_ID, society.id)
            .set(line.APPROPRIATION_ID, appropriation)
            .set(line.LINE_NUMBER, number)
            .set(line.KIND, kind)
            .set(line.GL_ACCOUNT_ID, society.tenant.accounts[account])
            .set(line.AMOUNT, BigDecimal(amount))
            .set(line.CREATED_AT, now)
            .set(line.UPDATED_AT, now)
            .execute()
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

    /** Runs the job of [run] of [declaration], as the worker would. */
    fun compute(
        society: Society,
        declaration: UUID,
        run: Int,
    ) = job.run(ComputeDividendJobRequest(society.id, declaration, run))

    /** Runs the job that posts [declaration], as the worker would. */
    fun post(
        society: Society,
        declaration: UUID,
    ) = posting.run(PostDividendJobRequest(society.id, declaration))

    /** Runs the job that pays [declaration] out for [actor], as the worker would. */
    fun payOut(
        society: Society,
        declaration: UUID,
        actor: UUID,
    ) = payout.run(PayDividendOutJobRequest(society.id, declaration, actor))

    /** Attaches a statement of capital to [declaration] as a row, with no file behind it. */
    fun attachEvidence(
        society: Society,
        declaration: UUID,
    ) {
        dsl
            .update(DIVIDEND_DECLARATION)
            .set(DIVIDEND_DECLARATION.CAPITAL_EVIDENCE_DOCUMENT_ID, evidence(society))
            .where(DIVIDEND_DECLARATION.ID.eq(declaration))
            .execute()
    }

    /** The row of a stored file of [society], with no file behind it. */
    fun evidence(society: Society): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(STORED_OBJECT)
            .set(STORED_OBJECT.ORGANISATION_ID, society.id)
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
    }

    companion object {
        private const val SHA256_BYTES = 32

        /** The end of the year the dividends are for. */
        val YEAR_END: LocalDate = LocalDate.of(2092, 12, 31)
    }
}

package com.finaxis.platform.accounting

import com.finaxis.platform.accounting.application.approvals.AccountingApprovalType
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_YEAR
import com.finaxis.platform.jooq.tables.references.BALANCE_WATCH_THRESHOLD
import com.finaxis.platform.jooq.tables.references.CHART_TEMPLATE
import com.finaxis.platform.jooq.tables.references.CHART_TEMPLATE_ADOPTION
import com.finaxis.platform.jooq.tables.references.EXCHANGE_RATE
import com.finaxis.platform.jooq.tables.references.EXCHANGE_RATE_TOLERANCE
import com.finaxis.platform.jooq.tables.references.FISCAL_PERIOD_CLOSE_REQUEST
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_MAPPING_SET
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL
import com.finaxis.platform.jooq.tables.references.MANUAL_JOURNAL_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.OPENING_BALANCE_BATCH
import com.finaxis.platform.jooq.tables.references.POSTING_RULE
import com.finaxis.platform.jooq.tables.references.POSTING_RULE_VERSION
import com.finaxis.platform.jooq.tables.references.POSTING_RULE_VERSION_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.SURPLUS_APPROPRIATION
import org.jooq.DSLContext
import org.jooq.Table
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Plants one pending record of each [AccountingApprovalType] as rows, all submitted at the same
 * instant: driving eleven maker-checker services to that state would test them, not the read.
 */
internal class PendingApprovalFixture(
    private val dsl: DSLContext,
) {
    /** When every record was last submitted, unless a plant says otherwise. */
    val submittedAt: OffsetDateTime = OffsetDateTime.parse("2026-12-22T09:14:03Z")

    /** A tenant, the [maker] of its records and the two people who submitted them in turn. */
    data class Books(
        val organisationId: UUID,
        val branch: UUID,
        val period: UUID,
        val maker: UUID,
        val submitter: UUID,
        val earlierSubmitter: UUID,
    )

    /** What was planted, with the names the period's label is made of. */
    data class Planted(
        val ids: Map<AccountingApprovalType, UUID>,
        val yearCode: String,
        val periodName: String,
        val rule: UUID,
    )

    fun plantOneOfEach(books: Books): Planted {
        val (yearCode, periodName) =
            dsl
                .select(ACCOUNTING_FISCAL_YEAR.YEAR_CODE, ACCOUNTING_FISCAL_PERIOD.PERIOD_NAME)
                .from(ACCOUNTING_FISCAL_PERIOD)
                .join(ACCOUNTING_FISCAL_YEAR)
                .on(ACCOUNTING_FISCAL_YEAR.ID.eq(ACCOUNTING_FISCAL_PERIOD.FISCAL_YEAR_ID))
                .where(ACCOUNTING_FISCAL_PERIOD.ID.eq(books.period))
                .fetchSingle()
        val rule = postingRule(books)
        return Planted(
            ids =
                mapOf(
                    AccountingApprovalType.GL_ACCOUNT to plantGlAccount(books),
                    AccountingApprovalType.MANUAL_JOURNAL to manualJournal(books),
                    AccountingApprovalType.FISCAL_PERIOD_CLOSE to periodClose(books),
                    AccountingApprovalType.POSTING_RULE_VERSION to ruleVersion(books, rule),
                    AccountingApprovalType.EXCHANGE_RATE to plantRate(books, "USD"),
                    AccountingApprovalType.EXCHANGE_RATE_TOLERANCE to tolerance(books),
                    AccountingApprovalType.ACCOUNT_MAPPING_SET to mappingSet(books),
                    AccountingApprovalType.OPENING_BALANCE to opening(books),
                    AccountingApprovalType.CHART_TEMPLATE_ADOPTION to adoption(books),
                    AccountingApprovalType.SURPLUS_APPROPRIATION to appropriation(books),
                    AccountingApprovalType.BALANCE_WATCH_THRESHOLD to threshold(books),
                ),
            yearCode = checkNotNull(yearCode),
            periodName = checkNotNull(periodName),
            rule = rule,
        )
    }

    fun plantGlAccount(books: Books): UUID =
        insert(
            GL_ACCOUNT,
            books,
            "account_code" to "1500",
            "account_name" to "Petty cash",
            "account_class" to "ASSET",
            "account_usage" to "POSTABLE",
            "currency_code" to "KES",
            "is_monetary" to true,
            "status" to SUBMITTED,
        ).also { submissions(GL_ACCOUNT_TRANSITION_LOG, books, it) }

    fun plantRate(
        books: Books,
        currency: String,
        proposedAt: OffsetDateTime = submittedAt,
    ): UUID =
        insert(
            EXCHANGE_RATE,
            books,
            "currency_code" to currency,
            "functional_currency_code" to "KES",
            "rate_type" to "CLOSING",
            "rate_date" to LocalDate.of(2026, 12, 31),
            "functional_per_unit_rate" to BigDecimal("129.5"),
            "status" to REQUESTED,
            "proposed_by" to books.maker,
            "proposed_at" to proposedAt,
        )

    /** Moves the record of [type] out of its pending status, as a decision by [checker] would. */
    fun decide(
        type: AccountingApprovalType,
        id: UUID,
        checker: UUID,
    ) {
        val decision = mapOf("decided_by" to checker, "decided_at" to submittedAt.plusHours(1))
        val refused = mapOf("status" to "REJECTED", "decision_reason" to "Not this one") + decision
        val (table, values) =
            mapOf(
                AccountingApprovalType.GL_ACCOUNT to
                    (GL_ACCOUNT to mapOf("status" to "ACTIVE")),
                AccountingApprovalType.MANUAL_JOURNAL to
                    (MANUAL_JOURNAL to mapOf("status" to "CANCELLED")),
                AccountingApprovalType.FISCAL_PERIOD_CLOSE to
                    (FISCAL_PERIOD_CLOSE_REQUEST to refused),
                AccountingApprovalType.POSTING_RULE_VERSION to
                    (POSTING_RULE_VERSION to mapOf("status" to "ACTIVE")),
                AccountingApprovalType.EXCHANGE_RATE to (EXCHANGE_RATE to refused),
                AccountingApprovalType.EXCHANGE_RATE_TOLERANCE to
                    (EXCHANGE_RATE_TOLERANCE to refused),
                AccountingApprovalType.ACCOUNT_MAPPING_SET to
                    (GL_ACCOUNT_MAPPING_SET to mapOf("status" to "APPROVED") + decision),
                AccountingApprovalType.OPENING_BALANCE to
                    (OPENING_BALANCE_BATCH to mapOf("status" to "CANCELLED")),
                AccountingApprovalType.CHART_TEMPLATE_ADOPTION to
                    (
                        CHART_TEMPLATE_ADOPTION to
                            mapOf("status" to "REJECTED", "status_reason" to "No") + decision
                    ),
                AccountingApprovalType.SURPLUS_APPROPRIATION to
                    (SURPLUS_APPROPRIATION to mapOf("status" to "CANCELLED")),
                AccountingApprovalType.BALANCE_WATCH_THRESHOLD to
                    (BALANCE_WATCH_THRESHOLD to refused),
            ).getValue(type)
        update(table, id, values)
    }

    private fun manualJournal(books: Books): UUID =
        insert(
            MANUAL_JOURNAL,
            books,
            "branch_id" to books.branch,
            "title" to "Rent accrual December",
            "narrative" to "December rent",
            "status" to SUBMITTED,
        ).also { submissions(MANUAL_JOURNAL_TRANSITION_LOG, books, it) }

    private fun postingRule(books: Books): UUID =
        insert(
            POSTING_RULE,
            books,
            "rule_code" to "LOAN_FEE",
            "rule_name" to "Loan fee",
            "event_code" to "LOAN_FEE_CHARGED",
        )

    private fun ruleVersion(
        books: Books,
        rule: UUID,
    ): UUID =
        insert(
            POSTING_RULE_VERSION,
            books,
            "posting_rule_id" to rule,
            "version_number" to 3,
            "status" to SUBMITTED,
            "effective_from" to LocalDate.of(2027, 1, 1),
        ).also { submissions(POSTING_RULE_VERSION_TRANSITION_LOG, books, it) }

    private fun periodClose(books: Books): UUID =
        insert(
            FISCAL_PERIOD_CLOSE_REQUEST,
            books,
            "fiscal_period_id" to books.period,
            "status" to REQUESTED,
            "close_before_period_end" to true,
            "request_reason" to "Month end",
            "requested_by" to books.maker,
            "requested_at" to submittedAt,
        )

    private fun tolerance(books: Books): UUID =
        insert(
            EXCHANGE_RATE_TOLERANCE,
            books,
            "tolerance_bps" to 50,
            "max_rate_age_days" to 3,
            "status" to REQUESTED,
            "proposed_by" to books.maker,
            "proposed_at" to submittedAt,
        )

    private fun threshold(books: Books): UUID =
        insert(
            BALANCE_WATCH_THRESHOLD,
            books,
            "watch_kind" to "SUSPENSE",
            "threshold_amount" to BigDecimal("1000"),
            "status" to REQUESTED,
            "proposed_by" to books.maker,
            "proposed_at" to submittedAt,
        )

    private fun mappingSet(books: Books): UUID =
        insert(
            GL_ACCOUNT_MAPPING_SET,
            books,
            "code" to "LOANS",
            "name" to "Loan accounts",
            "status" to SUBMITTED,
            "updated_by" to books.maker,
            *submission(books),
        )

    private fun opening(books: Books): UUID =
        insert(
            OPENING_BALANCE_BATCH,
            books,
            "opening_date" to LocalDate.of(2026, 1, 1),
            "functional_currency_code" to "KES",
            "status" to SUBMITTED,
            *submission(books),
        )

    private fun adoption(books: Books): UUID =
        insert(
            CHART_TEMPLATE_ADOPTION,
            books,
            "chart_template_id" to
                dsl
                    .select(CHART_TEMPLATE.ID)
                    .from(CHART_TEMPLATE)
                    .where(CHART_TEMPLATE.CODE.eq("SACCO-GENERIC"))
                    .orderBy(CHART_TEMPLATE.ID)
                    .limit(1)
                    .fetchSingle(CHART_TEMPLATE.ID),
            "language_code" to "en",
            "status" to SUBMITTED,
            *submission(books),
        )

    private fun appropriation(books: Books): UUID =
        insert(
            SURPLUS_APPROPRIATION,
            books,
            "year_end_date" to LocalDate.of(2025, 12, 31),
            "agm_date" to LocalDate.of(2026, 3, 31),
            "posting_date" to LocalDate.of(2026, 4, 1),
            "surplus_source" to "DECLARED",
            "net_surplus" to BigDecimal("1000"),
            "functional_currency_code" to "KES",
            "status" to SUBMITTED,
            *submission(books),
        )

    private fun submission(books: Books): Array<Pair<String, Any?>> =
        arrayOf("submitted_by" to books.submitter, "submitted_at" to submittedAt)

    /** Submitted by one person, sent back by another, then submitted again by a third. */
    private fun submissions(
        log: Table<*>,
        books: Books,
        id: UUID,
    ) {
        listOf(
            Triple("SUBMIT", books.earlierSubmitter, submittedAt.minusDays(2)),
            Triple("REJECT", uuidV7(), submittedAt.minusDays(1)),
            Triple("SUBMIT", books.submitter, submittedAt),
            Triple("OTHER", uuidV7(), submittedAt.plusDays(1)),
        ).forEach { (transition, actor, at) ->
            insert(
                log,
                books,
                "entity_id" to id,
                "transition_name" to transition,
                "status_from" to "DRAFT",
                "status_to" to SUBMITTED,
                "created_by" to actor,
                "created_at" to at,
            )
        }
    }

    private fun insert(
        table: Table<*>,
        books: Books,
        vararg values: Pair<String, Any?>,
    ): UUID {
        val id = uuidV7()
        val row =
            mapOf(
                "id" to id,
                "organisation_id" to books.organisationId,
                "created_by" to books.maker,
                "created_at" to submittedAt,
                "updated_at" to submittedAt,
            ) + values
        dsl.insertInto(table).set(row.mapKeys { (name, _) -> table.field(name) }).execute()
        return id
    }

    private fun update(
        table: Table<*>,
        id: UUID,
        values: Map<String, Any?>,
    ) {
        val rows =
            dsl
                .update(table)
                .set(values.mapKeys { (name, _) -> table.field(name) })
                .where(checkNotNull(table.field("id", UUID::class.java)).eq(id))
                .execute()
        check(rows == 1) { "no ${table.name} $id" }
    }

    private companion object {
        const val SUBMITTED = "PENDING_APPROVAL"
        const val REQUESTED = "PENDING"
    }
}

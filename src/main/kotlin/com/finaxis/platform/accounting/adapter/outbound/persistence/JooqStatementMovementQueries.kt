package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.reporting.ClassMovement
import com.finaxis.platform.accounting.application.reporting.MovementClass
import com.finaxis.platform.accounting.application.reporting.StatementMovementQueries
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import org.jooq.DSLContext
import org.jooq.Record3
import org.jooq.ResultQuery
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * The journal-side adapter behind [StatementMovementQueries]: read-only, and every statement
 * carries the tenant predicate in its own `WHERE`.
 */
@Component
class JooqStatementMovementQueries(
    private val dsl: DSLContext,
) : StatementMovementQueries {
    override fun movementsByClass(
        organisationId: UUID,
        branchId: UUID?,
        fromDate: LocalDate,
        toDate: LocalDate,
    ): List<ClassMovement> =
        movementsByClassQuery(organisationId, branchId, fromDate, toDate).fetch {
            ClassMovement(
                it.value1().requireValue(),
                CLASSED.getValue(it.value2().requireValue()),
                it.value3().requireValue(),
            )
        }

    /**
     * The window's journals from `idx_journal_entry_posting_date`, the journal each reversal
     * reverses read by its key, then the lines of the classed ones alone. The `LATERAL` with its
     * limit keeps that read one probe per header: a plain join was planned as a hash of every
     * header the tenant has. Visible to the plan test, which explains the SQL production runs.
     */
    internal fun movementsByClassQuery(
        organisationId: UUID,
        branchId: UUID?,
        fromDate: LocalDate,
        toDate: LocalDate,
    ): ResultQuery<Record3<UUID?, String?, BigDecimal>> {
        val original = JOURNAL_ENTRY.`as`("original")
        val reversed =
            DSL
                .lateral(
                    DSL
                        .select(original.ENTRY_TYPE)
                        .from(original)
                        .where(original.ORGANISATION_ID.eq(JOURNAL_ENTRY.ORGANISATION_ID))
                        .and(original.ID.eq(JOURNAL_ENTRY.REVERSES_JOURNAL_ENTRY_ID))
                        .limit(1),
                ).asTable("reversed")
        val movementClass =
            DSL.coalesce(reversed.field(original.ENTRY_TYPE), JOURNAL_ENTRY.ENTRY_TYPE)
        val signed =
            DSL.sum(
                DSL
                    .`when`(
                        JOURNAL_LINE.DIRECTION.eq(PostingSide.DEBIT.name),
                        JOURNAL_LINE.FUNCTIONAL_AMOUNT,
                    ).otherwise(JOURNAL_LINE.FUNCTIONAL_AMOUNT.neg()),
            )
        return dsl
            .select(JOURNAL_LINE.GL_ACCOUNT_ID, movementClass, signed)
            .from(JOURNAL_ENTRY)
            .leftJoin(reversed)
            .on(DSL.trueCondition())
            .join(JOURNAL_LINE)
            .on(
                JOURNAL_LINE.ORGANISATION_ID
                    .eq(JOURNAL_ENTRY.ORGANISATION_ID)
                    .and(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(JOURNAL_ENTRY.ID)),
            ).where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_ENTRY.POSTING_DATE.between(fromDate, toDate))
            .and(movementClass.`in`(CLASSED.keys))
            // The header's branch, which every line of it shares (`V40`): only the branch's classed
            // journals then have their lines read.
            .and(branchId?.let { JOURNAL_ENTRY.BRANCH_ID.eq(it) } ?: DSL.noCondition())
            .groupBy(JOURNAL_LINE.GL_ACCOUNT_ID, movementClass)
    }

    internal companion object {
        /**
         * The class of a journal of [type], null for ordinary activity. Exhaustive, so that a new
         * entry type states its own. A reversal has none of its own: it takes the reversed one's.
         */
        fun classOf(type: JournalEntryType): MovementClass? =
            when (type) {
                JournalEntryType.OPENING -> MovementClass.OPENING

                JournalEntryType.CLOSING -> MovementClass.CLOSING

                JournalEntryType.APPROPRIATION -> MovementClass.APPROPRIATION

                JournalEntryType.REVALUATION -> MovementClass.REVALUATION

                JournalEntryType.STANDARD,
                JournalEntryType.MANUAL,
                JournalEntryType.REVERSAL,
                JournalEntryType.ACCRUAL,
                -> null
            }

        /** The entry types with a class of their own, by stored name. */
        private val CLASSED: Map<String, MovementClass> =
            JournalEntryType.entries
                .mapNotNull { type -> classOf(type)?.let { type.name to it } }
                .toMap()
    }
}

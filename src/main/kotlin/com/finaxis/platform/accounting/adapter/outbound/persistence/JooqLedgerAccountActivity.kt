package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.LedgerAccountActivity
import com.finaxis.platform.accounting.LedgerAccountMovement
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** Answers [LedgerAccountActivity] from the journals. */
@Component
class JooqLedgerAccountActivity(
    private val dsl: DSLContext,
) : LedgerAccountActivity {
    override fun movementOf(
        organisationId: UUID,
        journalId: UUID,
        accountId: UUID,
    ): LedgerAccountMovement? {
        val signed =
            DSL
                .`when`(JOURNAL_LINE.DIRECTION.eq("DEBIT"), JOURNAL_LINE.AMOUNT)
                .otherwise(JOURNAL_LINE.AMOUNT.neg())
        val reversal = JOURNAL_ENTRY.`as`("reversal")
        return dsl
            .select(DSL.sum(signed), JOURNAL_LINE.SOURCE_MODULE)
            .from(JOURNAL_ENTRY)
            .join(JOURNAL_LINE)
            .on(JOURNAL_LINE.ORGANISATION_ID.eq(JOURNAL_ENTRY.ORGANISATION_ID))
            .and(JOURNAL_LINE.JOURNAL_ENTRY_ID.eq(JOURNAL_ENTRY.ID))
            .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_ENTRY.ID.eq(journalId))
            .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(accountId))
            .and(JOURNAL_ENTRY.REVERSES_JOURNAL_ENTRY_ID.isNull)
            .andNotExists(
                DSL
                    .selectOne()
                    .from(reversal)
                    .where(reversal.ORGANISATION_ID.eq(JOURNAL_ENTRY.ORGANISATION_ID))
                    .and(reversal.REVERSES_JOURNAL_ENTRY_ID.eq(JOURNAL_ENTRY.ID)),
            ).groupBy(JOURNAL_LINE.SOURCE_MODULE)
            .fetchOne {
                LedgerAccountMovement(checkNotNull(it.value1()), checkNotNull(it.value2()))
            }
    }

    override fun postersOf(
        organisationId: UUID,
        accountId: UUID,
        after: LocalDate?,
    ): Set<UUID> =
        dsl
            .selectDistinct(JOURNAL_LINE.CREATED_BY)
            .from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(accountId))
            .and(after?.let { JOURNAL_LINE.POSTING_DATE.gt(it) } ?: DSL.noCondition())
            .and(JOURNAL_LINE.CREATED_BY.isNotNull)
            .fetchSet { it.value1() }
            .filterNotNull()
            .toSet()
}

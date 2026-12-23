package com.finaxis.platform.accounting.adapter.outbound.persistence

import com.finaxis.platform.accounting.application.appropriation.ClosedYearSurplus
import com.finaxis.platform.accounting.domain.GlAccountDesignation
import com.finaxis.platform.accounting.domain.JournalEntryType
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * What the year-end close moved to retained earnings (#524): the lines of the `CLOSING` journals
 * dated the year end on the tenant's `RETAINED_EARNINGS` account, over every branch, served by
 * `idx_journal_line_account_date`. Whether there is a close at all is asked of the journals
 * (`idx_journal_entry_posting_date`): a close whose income and expense net to zero moves nothing
 * to retained earnings.
 */
@Component
class JooqClosedYearSurplus(
    private val dsl: DSLContext,
) : ClosedYearSurplus {
    override fun of(
        organisationId: UUID,
        yearEnd: LocalDate,
    ): BigDecimal? {
        val closed =
            dsl.fetchExists(
                JOURNAL_ENTRY,
                JOURNAL_ENTRY.ORGANISATION_ID
                    .eq(organisationId)
                    .and(JOURNAL_ENTRY.POSTING_DATE.eq(yearEnd))
                    .and(JOURNAL_ENTRY.ENTRY_TYPE.eq(JournalEntryType.CLOSING.name)),
            )
        if (!closed) return null
        val signed =
            DSL
                .`when`(
                    JOURNAL_LINE.DIRECTION.eq(PostingSide.CREDIT.name),
                    JOURNAL_LINE.FUNCTIONAL_AMOUNT,
                ).otherwise(JOURNAL_LINE.FUNCTIONAL_AMOUNT.neg())
        return dsl
            .select(DSL.sum(signed))
            .from(JOURNAL_LINE)
            .join(JOURNAL_ENTRY)
            .on(JOURNAL_ENTRY.ORGANISATION_ID.eq(JOURNAL_LINE.ORGANISATION_ID))
            .and(JOURNAL_ENTRY.ID.eq(JOURNAL_LINE.JOURNAL_ENTRY_ID))
            .join(GL_ACCOUNT)
            .on(GL_ACCOUNT.ORGANISATION_ID.eq(JOURNAL_LINE.ORGANISATION_ID))
            .and(GL_ACCOUNT.ID.eq(JOURNAL_LINE.GL_ACCOUNT_ID))
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(organisationId))
            .and(JOURNAL_LINE.POSTING_DATE.eq(yearEnd))
            .and(GL_ACCOUNT.DESIGNATION.eq(GlAccountDesignation.RETAINED_EARNINGS.name))
            .and(JOURNAL_ENTRY.ENTRY_TYPE.eq(JournalEntryType.CLOSING.name))
            .fetchOne()
            ?.value1()
            ?: BigDecimal.ZERO
    }
}

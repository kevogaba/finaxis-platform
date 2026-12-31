package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_SCHEDULE_LINE
import com.finaxis.platform.lending.application.message.LoanReminder
import com.finaxis.platform.lending.application.message.LoanReminderStore
import com.finaxis.platform.lending.domain.LoanStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** Reads the loans that a message is due about; tenant-scoped throughout. */
@Component
class JooqLoanReminderStore(
    private val dsl: DSLContext,
) : LoanReminderStore {
    override fun dueSoon(
        organisationId: UUID,
        today: LocalDate,
        until: LocalDate,
        after: UUID?,
        limit: Int,
    ): List<LoanReminder> {
        // Everything the schedule asks for until the instalment, set against what was paid of it.
        val earlier = LOAN_SCHEDULE_LINE.`as`("earlier")
        val askedUntil =
            DSL.field(
                dsl
                    .select(DSL.sum(earlier.PRINCIPAL_DUE.plus(earlier.INTEREST_DUE)))
                    .from(earlier)
                    .where(earlier.ORGANISATION_ID.eq(LOAN_ACCOUNT.ORGANISATION_ID))
                    .and(earlier.LOAN_ACCOUNT_ID.eq(LOAN_ACCOUNT.ID))
                    .and(earlier.SCHEDULE_VERSION.eq(LOAN_ACCOUNT.SCHEDULE_VERSION))
                    .and(earlier.DUE_ON.le(LOAN_SCHEDULE_LINE.DUE_ON)),
            )
        val dueOn = DSL.min(LOAN_SCHEDULE_LINE.DUE_ON)
        return dsl
            .select(LOAN_ACCOUNT.ID, LOAN_ACCOUNT.MEMBER_ID, dueOn)
            .from(LOAN_ACCOUNT)
            .join(LOAN_BALANCE)
            .on(LOAN_BALANCE.ORGANISATION_ID.eq(LOAN_ACCOUNT.ORGANISATION_ID))
            .and(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(LOAN_ACCOUNT.ID))
            .join(LOAN_SCHEDULE_LINE)
            .on(LOAN_SCHEDULE_LINE.ORGANISATION_ID.eq(LOAN_ACCOUNT.ORGANISATION_ID))
            .and(LOAN_SCHEDULE_LINE.LOAN_ACCOUNT_ID.eq(LOAN_ACCOUNT.ID))
            .and(LOAN_SCHEDULE_LINE.SCHEDULE_VERSION.eq(LOAN_ACCOUNT.SCHEDULE_VERSION))
            .where(running(organisationId, after))
            .and(LOAN_SCHEDULE_LINE.DUE_ON.between(today, until))
            .and(askedUntil.gt(LOAN_BALANCE.SCHEDULED_PAID))
            .groupBy(LOAN_ACCOUNT.ID, LOAN_ACCOUNT.MEMBER_ID)
            .orderBy(LOAN_ACCOUNT.ID)
            .limit(limit)
            .fetch { (id, member, due) ->
                LoanReminder(checkNotNull(id), checkNotNull(member), due)
            }
    }

    override fun late(
        organisationId: UUID,
        after: UUID?,
        limit: Int,
    ): List<LoanReminder> =
        dsl
            .select(LOAN_ACCOUNT.ID, LOAN_ACCOUNT.MEMBER_ID)
            .from(LOAN_ACCOUNT)
            .join(LOAN_BALANCE)
            .on(LOAN_BALANCE.ORGANISATION_ID.eq(LOAN_ACCOUNT.ORGANISATION_ID))
            .and(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(LOAN_ACCOUNT.ID))
            .where(running(organisationId, after))
            .and(LOAN_BALANCE.DAYS_PAST_DUE.gt(0))
            .orderBy(LOAN_ACCOUNT.ID)
            .limit(limit)
            .fetch { (id, member) -> LoanReminder(checkNotNull(id), checkNotNull(member)) }

    private fun running(
        organisationId: UUID,
        after: UUID?,
    ): Condition =
        LOAN_ACCOUNT.ORGANISATION_ID
            .eq(organisationId)
            .and(LOAN_ACCOUNT.STATUS.eq(LoanStatus.ACTIVE.name))
            .and(after?.let { LOAN_ACCOUNT.ID.gt(it) } ?: DSL.noCondition())
}

package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.LoanRestructureRecord
import com.finaxis.platform.jooq.tables.references.LOAN_RESTRUCTURE
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.change.LoanRestructure
import com.finaxis.platform.lending.application.change.LoanRestructureStore
import com.finaxis.platform.lending.application.change.NewLoanRestructure
import com.finaxis.platform.lending.application.change.ScheduleChange
import com.finaxis.platform.lending.domain.LoanApplicationKind
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID

/** `loan_restructure` (`V146`), always within one tenant. */
@Component
class JooqLoanRestructureStore(
    private val dsl: DSLContext,
) : LoanRestructureStore {
    override fun insert(
        loan: LoanAccount,
        new: NewLoanRestructure,
    ): LoanRestructure {
        // What the database keeps, so that a read answers the same.
        val now = OffsetDateTime.now().truncatedTo(ChronoUnit.MICROS)
        val row = dsl.newRecord(LOAN_RESTRUCTURE)
        row.organisationId = loan.organisationId
        row.loanAccountId = loan.id
        row.loanApplicationId = new.applicationId
        row.kind = new.kind.name
        row.fromScheduleVersion = new.versions.from
        row.toScheduleVersion = new.versions.to
        row.daysPastDueBefore = new.daysPastDueBefore
        row.capitalisedMovementId = new.capitalisedMovementId
        row.appliedOn = new.appliedOn
        row.appliedBy = new.appliedBy
        row.createdAt = now
        row.createdBy = new.appliedBy
        row.updatedAt = now
        row.updatedBy = new.appliedBy
        row.insert()
        return toRestructure(row)
    }

    override fun list(
        loan: LoanAccount,
        page: Int,
        size: Int,
    ): LendingPage<LoanRestructure> =
        LendingPage(
            items =
                dsl
                    .selectFrom(LOAN_RESTRUCTURE)
                    .where(of(loan))
                    .orderBy(LOAN_RESTRUCTURE.TO_SCHEDULE_VERSION.desc())
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch(::toRestructure),
            totalItems = dsl.fetchCount(LOAN_RESTRUCTURE, of(loan)).toLong(),
        )

    override fun countsOf(
        organisationId: UUID,
        loanIds: Collection<UUID>,
    ): Map<UUID, Int> {
        val count = DSL.count()
        return dsl
            .select(LOAN_RESTRUCTURE.LOAN_ACCOUNT_ID, count)
            .from(LOAN_RESTRUCTURE)
            .where(LOAN_RESTRUCTURE.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_RESTRUCTURE.LOAN_ACCOUNT_ID.`in`(loanIds))
            .groupBy(LOAN_RESTRUCTURE.LOAN_ACCOUNT_ID)
            .fetch()
            .associate { checkNotNull(it.value1()) to it.value2() }
    }

    private fun of(loan: LoanAccount): Condition =
        LOAN_RESTRUCTURE.ORGANISATION_ID
            .eq(loan.organisationId)
            .and(LOAN_RESTRUCTURE.LOAN_ACCOUNT_ID.eq(loan.id))

    private fun toRestructure(row: LoanRestructureRecord) =
        LoanRestructure(
            id = checkNotNull(row.id),
            loanId = checkNotNull(row.loanAccountId),
            applicationId = checkNotNull(row.loanApplicationId),
            kind = LoanApplicationKind.valueOf(checkNotNull(row.kind)),
            versions =
                ScheduleChange(
                    checkNotNull(row.fromScheduleVersion),
                    checkNotNull(row.toScheduleVersion),
                ),
            daysPastDueBefore = checkNotNull(row.daysPastDueBefore),
            capitalisedMovementId = row.capitalisedMovementId,
            appliedOn = checkNotNull(row.appliedOn),
            appliedBy = checkNotNull(row.appliedBy),
            createdAt = checkNotNull(row.createdAt).toInstant(),
        )
}

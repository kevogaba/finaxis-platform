package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.lending.application.accounts.ArrearsBand
import com.finaxis.platform.lending.application.accounts.LoanArrears
import com.finaxis.platform.lending.application.accounts.LoanArrearsStore
import com.finaxis.platform.lending.domain.LoanStatus
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.util.UUID

/** Adds the late loans up by how late they are, in one query. */
@Component
class JooqLoanArrearsStore(
    private val dsl: DSLContext,
) : LoanArrearsStore {
    override fun summary(
        organisationId: UUID,
        branches: Set<UUID>?,
    ): List<LoanArrears> {
        val overdue =
            LOAN_BALANCE.PRINCIPAL_DUE
                .plus(LOAN_BALANCE.INTEREST_DUE)
                .plus(LOAN_BALANCE.FEES_DUE)
                .plus(LOAN_BALANCE.PENALTY_DUE)
        return dsl
            .select(
                BAND,
                LOAN_ACCOUNT.CURRENCY_CODE,
                DSL.count(),
                DSL.sum(overdue),
                DSL.sum(LOAN_BALANCE.PRINCIPAL_OUTSTANDING),
            ).from(LOAN_ACCOUNT)
            .join(LOAN_BALANCE)
            .on(LOAN_BALANCE.ORGANISATION_ID.eq(LOAN_ACCOUNT.ORGANISATION_ID))
            .and(LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(LOAN_ACCOUNT.ID))
            .where(LOAN_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(LOAN_ACCOUNT.STATUS.eq(LoanStatus.ACTIVE.name))
            .and(LOAN_BALANCE.DAYS_PAST_DUE.gt(0))
            .and(branches?.let(LOAN_ACCOUNT.BRANCH_ID::`in`) ?: DSL.noCondition())
            .groupBy(BAND, LOAN_ACCOUNT.CURRENCY_CODE)
            .fetch {
                LoanArrears(
                    band = ArrearsBand.valueOf(it.value1()),
                    currencyCode = checkNotNull(it.value2()),
                    loans = it.value3().toLong(),
                    overdue = it.value4(),
                    outstandingPrincipal = it.value5(),
                )
            }.sortedWith(compareBy({ it.currencyCode }, { it.band }))
    }

    private companion object {
        val BAND: Field<String> =
            ArrearsBand.entries
                .filter { it.toDays != null }
                .fold(DSL.case_().`when`(DSL.falseCondition(), DSL.inline(""))) { bands, band ->
                    bands.`when`(
                        LOAN_BALANCE.DAYS_PAST_DUE.le(DSL.inline(checkNotNull(band.toDays))),
                        DSL.inline(band.name),
                    )
                }.otherwise(DSL.inline(ArrearsBand.entries.last().name))
    }
}

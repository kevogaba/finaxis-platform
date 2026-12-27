package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerAggregate
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.SubledgerProofQuery
import com.finaxis.platform.jooq.tables.references.TILL
import com.finaxis.platform.jooq.tables.references.TILL_MOVEMENT
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/**
 * Proves the cash in the tills and vaults against the `TELLER_CASH` control account (#574, ADR
 * 0067 M10). The aggregate sums movements, which have dates; a till's balance has none, so
 * [positionViolations] compares it with the movements. It reads on the transaction accounting
 * calls it in, whose snapshot the proof is of.
 */
@Component
class JooqTellerCashProof(
    private val dsl: DSLContext,
) : SubledgerProofProvider {
    override val providerName = "payments"

    override fun supports(kind: ControlSubledgerKind) = kind == ControlSubledgerKind.TELLER_CASH

    override fun aggregate(query: SubledgerProofQuery): SubledgerAggregate? {
        val held = DSL.sum(TILL_MOVEMENT.AMOUNT)
        val tills = DSL.countDistinct(TILL.ID)
        val row =
            dsl
                .select(held, tills)
                .from(TILL_MOVEMENT)
                .join(TILL)
                .on(TILL.ORGANISATION_ID.eq(TILL_MOVEMENT.ORGANISATION_ID))
                .and(TILL.ID.eq(TILL_MOVEMENT.TILL_ID))
                .where(TILL_MOVEMENT.ORGANISATION_ID.eq(query.organisationId))
                .and(TILL_MOVEMENT.BUSINESS_DATE.le(query.asOfDate))
                .and(TILL.CURRENCY_CODE.eq(query.currencyCode))
                .and(query.branchId?.let { TILL.BRANCH_ID.eq(it) } ?: DSL.noCondition())
                .fetchSingle()
        // The sum of no rows is null: the scope has no positions.
        return row.get(held)?.let {
            SubledgerAggregate(
                balance = it,
                currencyCode = query.currencyCode,
                positionCount = row.get(tills).toLong(),
            )
        }
    }

    override fun positionViolations(organisationId: UUID): Int {
        val moved =
            DSL.field(
                dsl
                    .select(DSL.coalesce(DSL.sum(TILL_MOVEMENT.AMOUNT), BigDecimal.ZERO))
                    .from(TILL_MOVEMENT)
                    .where(TILL_MOVEMENT.ORGANISATION_ID.eq(TILL.ORGANISATION_ID))
                    .and(TILL_MOVEMENT.TILL_ID.eq(TILL.ID)),
            )
        return dsl.fetchCount(
            TILL,
            TILL.ORGANISATION_ID.eq(organisationId).and(TILL.CASH_BALANCE.ne(moved)),
        )
    }
}

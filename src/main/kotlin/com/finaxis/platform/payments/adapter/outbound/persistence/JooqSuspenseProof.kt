package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.SubledgerAggregate
import com.finaxis.platform.accounting.SubledgerProofProvider
import com.finaxis.platform.accounting.SubledgerProofQuery
import com.finaxis.platform.jooq.tables.references.SUSPENSE_ITEM
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal

/**
 * Proves unidentified money against the `SUSPENSE` control account (#577, ADR 0067 M8): the items
 * opened by the date and not closed by it. Both dates are the business dates of the journals. It
 * reads on the transaction accounting calls it in, whose snapshot the proof is of.
 */
@Component
class JooqSuspenseProof(
    private val dsl: DSLContext,
) : SubledgerProofProvider {
    override val providerName = "payments-suspense"

    override fun supports(kind: ControlSubledgerKind) = kind == ControlSubledgerKind.SUSPENSE

    override fun aggregate(query: SubledgerProofQuery): SubledgerAggregate? {
        val waits =
            SUSPENSE_ITEM.CLOSED_ON.isNull.or(SUSPENSE_ITEM.CLOSED_ON.gt(query.asOfDate))
        val held =
            DSL.sum(DSL.`when`(waits, SUSPENSE_ITEM.AMOUNT).otherwise(DSL.inline(ZERO)))
        val open = DSL.count().filterWhere(waits)
        val row =
            dsl
                .select(held, open)
                .from(SUSPENSE_ITEM)
                .where(SUSPENSE_ITEM.ORGANISATION_ID.eq(query.organisationId))
                .and(SUSPENSE_ITEM.OPENED_ON.le(query.asOfDate))
                .and(SUSPENSE_ITEM.CURRENCY_CODE.eq(query.currencyCode))
                .and(query.branchId?.let { SUSPENSE_ITEM.BRANCH_ID.eq(it) } ?: DSL.noCondition())
                .fetchSingle()
        // The sum of no rows is null: the scope has no positions.
        return row.get(held)?.let {
            SubledgerAggregate(
                balance = it.negate(),
                currencyCode = query.currencyCode,
                positionCount = row.get(open).toLong(),
            )
        }
    }

    private companion object {
        val ZERO: BigDecimal = BigDecimal.ZERO
    }
}

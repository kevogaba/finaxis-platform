package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.TILL
import com.finaxis.platform.jooq.tables.references.TILL_SESSION
import com.finaxis.platform.payments.TillReadiness
import com.finaxis.platform.payments.UnsettledTills
import com.finaxis.platform.payments.domain.TillKind
import com.finaxis.platform.payments.domain.TillSessionStatus
import com.finaxis.platform.payments.domain.TillVarianceStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.util.UUID

/** Counts the tills whose day is not settled, in one read. */
@Component
class JooqTillReadiness(
    private val dsl: DSLContext,
) : TillReadiness {
    override fun unsettled(organisationId: UUID): UnsettledTills {
        val live = TILL_SESSION.ID.isNotNull
        val teller = TILL.KIND.eq(TillKind.TILL.name)
        val openTills = countOf(teller.and(live))
        val openVaults = countOf(TILL.KIND.eq(TillKind.VAULT.name).and(live))
        val pending = countOf(TILL_SESSION.VARIANCE_STATUS.eq(TillVarianceStatus.PENDING.name))
        val unattended = countOf(teller.and(live.not()).and(TILL.CASH_BALANCE.gt(BigDecimal.ZERO)))
        val row =
            dsl
                .select(openTills, openVaults, pending, unattended)
                .from(TILL)
                .leftJoin(TILL_SESSION)
                .on(TILL_SESSION.ORGANISATION_ID.eq(TILL.ORGANISATION_ID))
                .and(TILL_SESSION.TILL_ID.eq(TILL.ID))
                .and(TILL_SESSION.STATUS.ne(TillSessionStatus.CLOSED.name))
                .where(TILL.ORGANISATION_ID.eq(organisationId))
                .fetchSingle()
        return UnsettledTills(
            openTills = row.get(openTills),
            openVaults = row.get(openVaults),
            pendingVariances = row.get(pending),
            unattendedCash = row.get(unattended),
        )
    }

    private fun countOf(condition: Condition) = DSL.count().filterWhere(condition)
}

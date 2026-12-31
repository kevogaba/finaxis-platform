package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.ORGANISATION
import org.jooq.DSLContext
import java.util.UUID

/** The functional currency of a tenant, which every amount of the set-up is in. */
internal fun DSLContext.currencyOf(organisationId: UUID): String =
    checkNotNull(
        select(ORGANISATION.BASE_CURRENCY_CODE)
            .from(ORGANISATION)
            .where(ORGANISATION.ID.eq(organisationId))
            .fetchSingle()
            .value1(),
    )

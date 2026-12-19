package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.ORGANISATION_REGULATORY_BINDING
import com.finaxis.platform.regulatory.application.resolution.TenantPackBindingLookup
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * The `organisation_regulatory_binding` answer to [TenantPackBindingLookup] (#512, ADR 0060 W3
 * step 1; replaces the #510 placeholder, which reported no binding for any tenant).
 *
 * A binding answers on a date when its status is `ACTIVE` or `ENDED` and the date lies in its
 * window. **Both ends are inclusive**, as the ERD's M9 and the exclusion constraint's `'[]'` range
 * require: an `ENDED` binding answers on its `effective_to` day, and a successor starting the day
 * after answers from its own start. The exclusion constraint keeps at most one such row per
 * organisation and date, so `fetchOne` cannot see two.
 *
 * The read takes no lock. It joins the caller's transaction, or autocommits when there is none, as
 * #510 decision E requires: a policy resolution sees the bindings committed before it started.
 */
@Component
class JooqTenantPackBindingLookup(
    private val dsl: DSLContext,
) : TenantPackBindingLookup {
    override fun boundPackId(
        organisationId: UUID,
        businessDate: LocalDate,
    ): UUID? =
        dsl
            .select(ORGANISATION_REGULATORY_BINDING.PACK_ID)
            .from(ORGANISATION_REGULATORY_BINDING)
            .where(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID.eq(organisationId))
            .and(ORGANISATION_REGULATORY_BINDING.STATUS.`in`(IN_FORCE_STATUSES))
            .and(ORGANISATION_REGULATORY_BINDING.EFFECTIVE_FROM.le(businessDate))
            .and(
                ORGANISATION_REGULATORY_BINDING.EFFECTIVE_TO
                    .isNull()
                    .or(ORGANISATION_REGULATORY_BINDING.EFFECTIVE_TO.ge(businessDate)),
            ).fetchOne(ORGANISATION_REGULATORY_BINDING.PACK_ID)

    private companion object {
        /** The statuses that bind a tenant to a pack on a date, as the table stores them. */
        val IN_FORCE_STATUSES: List<String> =
            listOf(
                RegulatoryBindingStatus.ACTIVE.name,
                RegulatoryBindingStatus.ENDED.name,
            )
    }
}

package com.finaxis.platform.accounting.adapter.outbound.regulatory

import com.finaxis.platform.accounting.application.appropriation.ReserveMinimum
import com.finaxis.platform.accounting.application.appropriation.ReserveMinimumPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/**
 * The statutory minimum transfer to the reserve, read from the tenant's bound pack (#524, R4).
 * It catches nothing: with no binding, no version or no value the act is refused. The percentage
 * and the version that set it come from one snapshot.
 */
@Component
class RegulatoryReserveMinimumPolicy(
    private val policy: RegulatoryPolicy,
) : ReserveMinimumPolicy {
    override fun on(
        organisationId: UUID,
        date: LocalDate,
    ): ReserveMinimum {
        val snapshot = policy.forTenant(organisationId, date)
        return ReserveMinimum(snapshot.reserveTransferMinOfSurplus(), snapshot.packVersionId)
    }
}

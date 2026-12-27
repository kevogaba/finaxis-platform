package com.finaxis.platform.payments.application.receipt

import com.finaxis.platform.common.payments.PaymentsCutover
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.PaymentErrors
import com.finaxis.platform.payments.application.allocation.ObligationProviders
import com.finaxis.platform.payments.application.conflict
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Judges whether a tenant can let every payment come through a receipt (#583, ADR 0067 M16): its
 * own mapping set clears in the designated account, and so does the event of each product.
 */
@Component
class ReceiptsReadiness(
    private val tenants: PaymentTenantLookup,
    private val posting: ReceiptPosting,
    private val providers: ObligationProviders,
) : PaymentsCutover {
    @Transactional(propagation = Propagation.MANDATORY)
    override fun requireReady(organisationId: UUID) {
        val today =
            tenants.currentBusinessDate(organisationId)
                ?: conflict(PaymentErrors.DAY_NOT_OPEN, "The organisation has no business date.")
        posting.tenantSet(organisationId)
        val waiting = providers.unready(organisationId, today)
        if (waiting.isNotEmpty()) {
            conflict(
                PaymentErrors.CUT_OVER_NOT_READY,
                "These events do not take money from the receipts clearing account: " +
                    "${waiting.joinToString()}.",
            )
        }
    }
}

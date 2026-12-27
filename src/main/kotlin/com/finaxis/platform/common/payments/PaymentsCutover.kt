package com.finaxis.platform.common.payments

import java.util.UUID

/**
 * Whether a tenant can let all its payments come through receipts (#583, ADR 0067 M16). It is
 * asked in the transaction that switches the tenant over, and checks no permission.
 */
fun interface PaymentsCutover {
    /**
     * Refuses unless every product would take its money out of the tenant's receipts clearing
     * account: until then a product's rule may debit a bank account there.
     */
    fun requireReady(organisationId: UUID)
}

/**
 * Whether a tenant's payments come through receipts only (ADR 0067 M16). A product that also takes
 * a payment without one refuses it then, so that no payment is credited twice. It never goes back
 * to false.
 */
fun interface ReceiptsOnly {
    /** Whether [organisationId] was switched over. */
    fun isOn(organisationId: UUID): Boolean
}

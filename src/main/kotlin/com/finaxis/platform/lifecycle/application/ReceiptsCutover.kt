package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.payments.PaymentsCutover
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The one-way setting `payments_through_receipts` (#583, ADR 0067 M16): turned on once every
 * product is ready, and never off, because two ways in would mean two sets of references.
 */
@Component
class ReceiptsCutover(
    private val organisations: OrganisationLifecycleProvisioningStore,
    private val settings: OrganisationSettingsStore,
    private val payments: PaymentsCutover,
) {
    /**
     * Refuses a write of [value] to [key], or its removal when null, that the cut-over does not
     * allow; every other key passes. The organisation row is held, so two writes never cross.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun require(
        organisationId: UUID,
        key: String,
        value: String?,
    ) {
        if (key != TenantSettingCatalog.PAYMENTS_THROUGH_RECEIPTS_KEY) return
        organisations.lockOrganisation(organisationId)
        val on = settings.lockedCurrentSetting(organisationId, key)?.value == ON
        if (on && value != ON) {
            throw ConflictException(
                code = LifecycleErrorCodes.RECEIPTS_ONLY_IS_FINAL,
                safeDetail = "Payments through receipts cannot be turned off again.",
            )
        }
        if (!on && value == ON) payments.requireReady(organisationId)
    }

    private companion object {
        const val ON = "true"
    }
}

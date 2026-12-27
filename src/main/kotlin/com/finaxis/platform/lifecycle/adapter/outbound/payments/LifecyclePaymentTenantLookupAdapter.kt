package com.finaxis.platform.lifecycle.adapter.outbound.payments

import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.lifecycle.application.BranchPostingLock
import com.finaxis.platform.lifecycle.application.BusinessDateStore
import com.finaxis.platform.lifecycle.application.OrganisationBootstrapStore
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.lifecycle.domain.BranchLifecycleState
import com.finaxis.platform.lifecycle.domain.TenantSettingCatalog
import com.finaxis.platform.payments.PaymentPlaceNames
import com.finaxis.platform.payments.PaymentTenantLookup
import org.jooq.DSLContext
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Answers the payments module's questions about the tenant's names, currency and branches. */
@Component
class LifecyclePaymentTenantLookupAdapter(
    private val organisations: OrganisationBootstrapStore,
    private val branches: BranchPostingLock,
    private val businessDates: BusinessDateStore,
    private val settings: OrganisationSettingsStore,
    private val dsl: DSLContext,
) : PaymentTenantLookup {
    override fun functionalCurrency(organisationId: UUID): String? =
        organisations.baseCurrencyCode(organisationId)

    override fun lockBranchIsActive(
        organisationId: UUID,
        branchId: UUID,
    ): Boolean? =
        branches.lockBranchState(organisationId, branchId)?.let {
            it == BranchLifecycleState.ACTIVE
        }

    override fun lockOpenBusinessDate(organisationId: UUID): LocalDate? =
        businessDates
            .lockCurrentForPosting(organisationId)
            ?.takeIf { it.status == OPEN }
            ?.currentBusinessDate

    override fun placeNames(
        organisationId: UUID,
        branchId: UUID,
    ): PaymentPlaceNames? =
        dsl
            .select(ORGANISATION.DISPLAY_NAME, BRANCH.BRANCH_NAME)
            .from(BRANCH)
            .join(ORGANISATION)
            .on(ORGANISATION.ID.eq(BRANCH.ORGANISATION_ID))
            .where(BRANCH.ORGANISATION_ID.eq(organisationId))
            .and(BRANCH.ID.eq(branchId))
            .fetchOne { PaymentPlaceNames(checkNotNull(it.value1()), checkNotNull(it.value2())) }

    override fun currentBusinessDate(organisationId: UUID): LocalDate? =
        businessDates.current(organisationId)?.currentBusinessDate

    override fun paymentsMappingSetId(organisationId: UUID): UUID? =
        setting(organisationId, TenantSettingCatalog.PAYMENTS_MAPPING_SET_KEY)
            ?.let(UUID::fromString)

    override fun cashDenominations(organisationId: UUID): List<BigDecimal> =
        setting(organisationId, TenantSettingCatalog.CASH_DENOMINATIONS_KEY)
            .orEmpty()
            .split(',')
            .mapNotNull { it.trim().toBigDecimalOrNull() }
            .sortedDescending()

    private fun setting(
        organisationId: UUID,
        key: String,
    ): String? = settings.currentSettings(organisationId, setOf(key))[key]

    private companion object {
        const val OPEN = "OPEN"
    }
}

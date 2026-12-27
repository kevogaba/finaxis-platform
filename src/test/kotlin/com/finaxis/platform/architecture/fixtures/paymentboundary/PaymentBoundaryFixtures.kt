package com.finaxis.platform.architecture.fixtures.paymentboundary

import com.finaxis.platform.common.payments.ObligationProvider
import com.finaxis.platform.common.payments.ObligationQuery
import com.finaxis.platform.jooq.tables.references.SETTLEMENT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.payments.PaymentTenantLookup
import com.finaxis.platform.payments.application.profile.FileProfileStore
import com.finaxis.platform.shares.ShareContributions
import org.jooq.DSLContext
import java.util.UUID

/** Deliberately non-compliant: stands for a payments class that names a product. */
class ProductPortCaller(
    private val shares: ShareContributions,
) {
    fun port() = shares
}

/** Deliberately non-compliant: stands for a payments class that reads a product's table. */
class ProductTableReader(
    private val dsl: DSLContext,
) {
    fun count(): Int = dsl.fetchCount(SHARE_ACCOUNT)
}

/** Compliant: stands for a payments class that asks the products through the port. */
class ObligationCaller(
    private val provider: ObligationProvider,
    private val dsl: DSLContext,
) {
    fun read(query: ObligationQuery) = provider.obligationsOf(query)

    fun count(): Int = dsl.fetchCount(SETTLEMENT_ACCOUNT)
}

/** Deliberately non-compliant: a class outside payments that reaches into it. */
class PaymentStoreConsumer(
    private val profiles: FileProfileStore,
) {
    fun store() = profiles
}

/** Compliant outside payments: names a port of its base package. */
class PaymentPortConsumer(
    private val tenants: PaymentTenantLookup,
) {
    fun currency(organisationId: UUID) = tenants.functionalCurrency(organisationId)
}

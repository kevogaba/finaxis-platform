package com.finaxis.platform.segregation

import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.GUARANTEE
import com.finaxis.platform.jooq.tables.references.GUARANTEE_LIEN
import com.finaxis.platform.jooq.tables.references.GUARANTEE_MOVEMENT
import org.jooq.DSLContext
import org.jooq.impl.DSL
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/** Plants an ACTIVE guarantee that another member gave for a running loan (#625), as rows. */
internal fun DSLContext.seedGuarantee(
    holder: ShareAccountSeeder.Holder,
    loan: UUID,
    application: UUID,
): UUID {
    val now = OffsetDateTime.now()
    val guarantee =
        newRecord(GUARANTEE).apply {
            organisationId = holder.organisation
            guarantorMemberId = holder.receiver
            borrowerMemberId = holder.member
            loanApplicationId = application
            loanAccountId = loan
            branchId = holder.branch
            currencyCode = "KES"
            amount = BigDecimal.TEN
            releaseRule = "PRO_RATA"
            status = "ACTIVE"
            securedPrincipal = BigDecimal.TEN
            exposure = BigDecimal.TEN
            activatedOn = holder.today
            createdAt = now
            createdBy = holder.admin
            updatedAt = now
            updatedBy = holder.admin
            insert()
        }
    newRecord(GUARANTEE_MOVEMENT).apply {
        organisationId = holder.organisation
        guaranteeId = guarantee.id
        movementType = "PLACED"
        amount = BigDecimal.TEN
        exposureAfter = BigDecimal.TEN
        valueDate = holder.today
        createdAt = now
        createdBy = holder.admin
        insert()
    }
    lien(holder, guarantee.id!!, now)
    return guarantee.id!!
}

/** Any account of the tenant: the row only has to be its own. */
private fun DSLContext.lien(
    holder: ShareAccountSeeder.Holder,
    guarantee: UUID,
    now: OffsetDateTime,
) {
    val account =
        fetchValue(
            DSL
                .select(DEPOSIT_ACCOUNT.ID)
                .from(DEPOSIT_ACCOUNT)
                .where(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(holder.organisation))
                .limit(1),
        )
    newRecord(GUARANTEE_LIEN).apply {
        organisationId = holder.organisation
        guaranteeId = guarantee
        depositAccountId = account
        holdReference = "$guarantee:$account"
        amount = BigDecimal.TEN
        createdAt = now
        createdBy = holder.admin
        updatedAt = now
        updatedBy = holder.admin
        insert()
    }
}

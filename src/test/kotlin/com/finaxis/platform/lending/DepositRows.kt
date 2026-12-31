package com.finaxis.platform.lending

import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import org.jooq.DSLContext
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/** Gives [member] an account of [family] that holds [amount], under a product of its own. */
internal fun DSLContext.depositOf(
    at: Office,
    member: UUID,
    family: String,
    amount: String,
): UUID {
    val now = OffsetDateTime.now()
    val product =
        newRecord(DEPOSIT_PRODUCT)
            .apply {
                organisationId = at.tenant.id
                code = family
                name = "Deposits of $family"
                depositFamily = family
                productType = if (family == "BOSA") "MEMBER_DEPOSIT" else "ORDINARY"
                currencyCode = "KES"
                createdAt = now
                updatedAt = now
                insert()
            }.id!!
    return depositAccount(at, member, product, BigDecimal(amount))
}

/** An open account of [member] under [product] that holds [amount]. */
internal fun DSLContext.depositAccount(
    at: Office,
    member: UUID,
    product: UUID,
    amount: BigDecimal,
): UUID {
    val now = OffsetDateTime.now()
    val family =
        fetchSingle(DEPOSIT_PRODUCT, DEPOSIT_PRODUCT.ID.eq(product)).depositFamily
    val account =
        newRecord(DEPOSIT_ACCOUNT)
            .apply {
                organisationId = at.tenant.id
                memberId = member
                depositProductId = product
                depositFamily = family
                branchId = at.tenant.branch
                accountNumber = "$family-$member"
                status = "OPEN"
                openedOn = at.tenant.today
                createdAt = now
                updatedAt = now
                insert()
            }.id!!
    newRecord(DEPOSIT_BALANCE).apply {
        depositAccountId = account
        organisationId = at.tenant.id
        ledgerBalance = amount
        accruedInterest = BigDecimal.ZERO
        createdAt = now
        updatedAt = now
        insert()
    }
    return account
}

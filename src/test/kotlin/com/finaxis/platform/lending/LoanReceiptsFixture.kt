package com.finaxis.platform.lending

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT_MAPPING
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.payments.ReceiptFixture
import com.finaxis.platform.payments.ReceiptFixture.Receiver
import java.util.UUID

/**
 * A society that lends and takes its members' money through receipts (#616): one tenant of
 * [LoanAccountFixture] that [ReceiptFixture] sets up as well, whose loans are repaid out of the
 * receipts clearing account.
 */
internal class LoanReceiptsFixture(
    private val receipts: ReceiptFixture,
    private val loans: LoanAccountFixture,
    private val database: IsolatedPostgresDatabase,
) {
    /** The one tenant as each of the two fixtures sees it. */
    data class Setting(
        val office: Office,
        val receiver: Receiver,
    )

    /** A society with open books, a loan product, a bank account and tills. */
    fun setting(): Setting {
        val office = loans.office()
        val own = office.society.accounts
        retire(own.getValue(AccountRole.CLEARING), "1910")
        retire(own.getValue(AccountRole.PAYOUTS_CLEARING), "2990")
        val lender = office.tenant
        val tills = receipts.payouts.tills
        val tenant =
            tills.payments.adopt(
                lender.id,
                lender.branch,
                lender.maker to lender.checker,
                code = "1011",
            )
        val payer = receipts.payouts.payer(tills.society(tenant, booksOpen = true))
        val receiver = receipts.receiver(payer)
        val set = office.society.mappingSet
        map(set, AccountRole.CLEARING, receiver.clearing)
        map(set, AccountRole.PAYOUTS_CLEARING, payer.clearing)
        return Setting(office, receiver)
    }

    /** Frees the designation and the code of [account], which the receipts bring their own of. */
    private fun retire(
        account: UUID,
        code: String,
    ) {
        database.ownerDsl
            .update(GL_ACCOUNT)
            .setNull(GL_ACCOUNT.DESIGNATION)
            .set(GL_ACCOUNT.ACCOUNT_CODE, code)
            .where(GL_ACCOUNT.ID.eq(account))
            .execute()
    }

    private fun map(
        set: UUID,
        role: AccountRole,
        account: UUID,
    ) {
        database.ownerDsl
            .update(GL_ACCOUNT_MAPPING)
            .set(GL_ACCOUNT_MAPPING.GL_ACCOUNT_ID, account)
            .where(GL_ACCOUNT_MAPPING.MAPPING_SET_ID.eq(set))
            .and(GL_ACCOUNT_MAPPING.ACCOUNT_ROLE.eq(role.name))
            .execute()
    }
}

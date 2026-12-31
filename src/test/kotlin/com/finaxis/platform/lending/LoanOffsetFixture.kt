package com.finaxis.platform.lending

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.roleLeg
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.jooq.tables.records.LoanProductVersionRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_BALANCE
import com.finaxis.platform.jooq.tables.references.LOAN_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_BALANCE
import com.finaxis.platform.jooq.tables.references.SHARE_CAPITAL_TOTAL
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT
import com.finaxis.platform.jooq.tables.references.SHARE_PRODUCT_VERSION
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.LoanFact
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/** Members with a loan and money of their own that may pay it (#611). */
internal class LoanOffsetFixture(
    context: ApplicationContext,
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    private val api: LendingApi,
) {
    private val payouts = LoanPayoutFixture(context, dsl, database, api)
    val accounts = payouts.accounts
    private val products = accounts.applications.products
    private val journals = JournalSchemaFixture(dsl)

    /** An office whose pack lets a member's own money pay a loan as soon as they were told. */
    fun office(change: LoanProductVersionRecord.() -> Unit = {}): Office =
        accounts.office(
            law =
                mapOf("deposit_offset_notice_days" to "0", "share_offset_notice_days" to "0"),
            change = change,
        )

    /** An officer who may ask for an offset of savings or shares and approve one. */
    fun officer(
        at: Office,
        vararg codes: String = ALL_CODES,
    ): UUID = accounts.lending.officer(at.tenant.id, *codes)

    /**
     * A savings account of [member] that holds [amount]. Its product pays loans on the accounts of
     * the loan, or with [elsewhere] its fees on another one.
     */
    fun savings(
        at: Office,
        member: UUID,
        amount: String,
        elsewhere: Boolean = false,
    ): UUID {
        val account = payouts.savings(at, member, elsewhere)
        dsl
            .update(DEPOSIT_BALANCE)
            .set(DEPOSIT_BALANCE.LEDGER_BALANCE, BigDecimal(amount))
            .where(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(account))
            .execute()
        LoanFact.entries.forEach {
            rule(at, "SAVINGS_OFFSET_$it", AccountRole.SAVINGS_DEPOSITS, it, DEPOSIT_FACTS)
        }
        return account
    }

    /** A share account of [member] that holds [amount] of shares a default may take. */
    fun shares(
        at: Office,
        member: UUID,
        amount: String,
    ): UUID {
        val control =
            journals.insertControlAccount(
                at.tenant.id,
                "3000",
                "EQUITY",
                ControlSubledgerKind.SHARE_CAPITAL,
            )
        val set =
            products.mappingSet(
                at.society,
                at.society.accounts + (AccountRole.SHARE_CAPITAL to control),
            )
        LoanFact.entries.forEach {
            rule(at, "SHARE_OFFSET_$it", AccountRole.SHARE_CAPITAL, it, SHARE_FACTS)
        }
        val product = shareProduct(at, set)
        return shareAccount(at, member, product, BigDecimal(amount))
    }

    private fun rule(
        at: Office,
        event: String,
        from: AccountRole,
        part: LoanFact,
        facts: Pair<String, String>,
    ) {
        val to =
            when (part) {
                LoanFact.PRINCIPAL -> AccountRole.PRINCIPAL
                LoanFact.INTEREST -> AccountRole.INTEREST_RECEIVABLE
                LoanFact.FEES -> AccountRole.FEES_RECEIVABLE
            }
        products.approveRule(
            at.society,
            event,
            listOf(
                roleLeg(1, PostingSide.DEBIT, from).copy(amountSource = facts.first),
                roleLeg(2, PostingSide.CREDIT, to).copy(amountSource = facts.second),
            ),
        )
    }

    private fun shareProduct(
        at: Office,
        set: UUID,
    ): UUID {
        val now = OffsetDateTime.now()
        val product =
            dsl
                .newRecord(SHARE_PRODUCT)
                .apply {
                    organisationId = at.tenant.id
                    code = "VOL"
                    name = "Voluntary shares"
                    shareClass = "VOLUNTARY"
                    currencyCode = "KES"
                    createdAt = now
                    updatedAt = now
                    insert()
                }.id!!
        dsl.newRecord(SHARE_PRODUCT_VERSION).apply {
            organisationId = at.tenant.id
            shareProductId = product
            versionNumber = 1
            status = "APPROVED"
            parValue = BigDecimal.ONE
            minimumPaid = BigDecimal.ZERO
            transferable = true
            refundRule = "NEVER"
            seizableOnDefault = true
            mappingSetId = set
            effectiveFrom = at.tenant.today
            proposedBy = at.tenant.maker
            proposedAt = now
            decidedBy = at.tenant.checker
            decidedAt = now
            createdAt = now
            updatedAt = now
            insert()
        }
        return product
    }

    private fun shareAccount(
        at: Office,
        member: UUID,
        product: UUID,
        amount: BigDecimal,
    ): UUID {
        val now = OffsetDateTime.now()
        val account =
            dsl
                .newRecord(SHARE_ACCOUNT)
                .apply {
                    organisationId = at.tenant.id
                    memberId = member
                    shareProductId = product
                    branchId = at.tenant.branch
                    accountNumber = "V-$member"
                    status = "OPEN"
                    openedOn = at.tenant.today
                    createdAt = now
                    updatedAt = now
                    insert()
                }.id!!
        dsl.newRecord(SHARE_BALANCE).apply {
            shareAccountId = account
            organisationId = at.tenant.id
            paidAmount = amount
            createdAt = now
            updatedAt = now
            insert()
        }
        dsl.newRecord(SHARE_CAPITAL_TOTAL).apply {
            organisationId = at.tenant.id
            currencyCode = "KES"
            paidAmount = amount
            createdAt = now
            updatedAt = now
            insert()
        }
        return account
    }

    /** Asks as [person] that [account], savings unless [more] says shares, pays [amount]. */
    @Suppress("LongParameterList") // Named at each call; what is not said is the usual request.
    fun ask(
        at: Office,
        person: UUID,
        loan: UUID,
        account: UUID,
        amount: String,
        more: Map<String, Any?> = emptyMap(),
    ): LendingApi.Answer =
        api.post(
            at.tenant.id,
            person,
            "${ApiPaths.LOANS}/$loan/offsets",
            mapOf(
                "payer" to "DEPOSITS",
                "account_id" to "$account",
                "amount" to amount,
                "notice_given_on" to at.tenant.today.asApiDate(),
                "reason" to "In arrears",
            ) + more,
        )

    /** Approves the request [offset] about [loan] as [person]. */
    fun approve(
        at: Office,
        person: UUID,
        loan: UUID,
        offset: UUID,
        key: UUID = uuidV7(),
    ): LendingApi.Answer =
        api.post(
            at.tenant.id,
            person,
            "${ApiPaths.LOANS}/$loan/offsets/$offset/approve",
            key = key,
        )

    /** What a request about shares says beside the usual. */
    fun ofShares(officer: UUID): Map<String, Any?> =
        mapOf(
            "payer" to "SHARES",
            "share_offset_kind" to "DEFAULT_SEIZURE",
            "approving_officers" to listOf("$officer"),
        )

    /** The balance row of [loan]. */
    fun balance(loan: LoanAccount) =
        dsl.fetchSingle(LOAN_BALANCE, LOAN_BALANCE.LOAN_ACCOUNT_ID.eq(loan.id))

    /** The row of [loan]. */
    fun row(loan: LoanAccount) = dsl.fetchSingle(LOAN_ACCOUNT, LOAN_ACCOUNT.ID.eq(loan.id))

    /** The movements of [loan] of [type], the oldest first. */
    fun movements(
        loan: LoanAccount,
        type: String,
    ) = dsl
        .selectFrom(LOAN_MOVEMENT)
        .where(LOAN_MOVEMENT.LOAN_ACCOUNT_ID.eq(loan.id))
        .and(LOAN_MOVEMENT.MOVEMENT_TYPE.eq(type))
        .orderBy(LOAN_MOVEMENT.ID)
        .fetch()

    companion object {
        private val ALL_CODES =
            arrayOf(
                LendingPermissions.LOAN_OFFSET,
                "savings.offset",
                "share_offset.request",
                "share_offset.approve",
            )
        private val DEPOSIT_FACTS = "DEPOSIT_OUT" to "DEPOSIT_IN"
        private val SHARE_FACTS = "SHARE_CAPITAL" to "LOAN_PAID"
    }
}

package com.finaxis.platform.payments

import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.application.posting.FinancialFact
import com.finaxis.platform.accounting.application.posting.PostFinancialFactsCommand
import com.finaxis.platform.accounting.application.posting.PostingIntent
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.application.posting.PostingTransactions
import com.finaxis.platform.accounting.approvedMappingSet
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.accounting.domain.AccountingSourceReference
import com.finaxis.platform.accounting.domain.LegAccount
import com.finaxis.platform.accounting.domain.MonetaryAmount
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.roleLeg
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.common.payments.PayoutDispatcher
import com.finaxis.platform.common.payments.PayoutRequest
import com.finaxis.platform.common.payments.PayoutTicket
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.member.MemberSchemaFixture
import com.finaxis.platform.payments.TillFixture.Society
import com.finaxis.platform.payments.application.actingFor
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.util.UUID

/**
 * A society that pays its members (#572): what [TillFixture] gives, with the payouts clearing
 * account, the rule of a payout, and a product ([TestPayoutSource]) that owes members money.
 */
internal class PayoutFixture(
    private val context: ApplicationContext,
    private val dsl: DSLContext,
) {
    /** The society behind it, its books and people. */
    val tills = TillFixture(context, dsl)
    private val schema = JournalSchemaFixture(dsl)
    private val members = MemberSchemaFixture(dsl)

    /** The society, its accounts for payouts and the person who has the product pay. */
    data class Payer(
        val society: Society,
        /** The account a payout leaves, in the books. */
        val bank: UUID,
        val clearing: UUID,
        val owed: UUID,
        val mappingSet: UUID,
        val officer: UUID,
    ) {
        /** The tenant and its two people. */
        val tenant get() = society.tenant
    }

    /** A new society, or [society] made one that pays its members. */
    fun payer(society: Society = tills.society()): Payer {
        val tenant = society.tenant
        listOf(tenant.maker, tenant.checker).forEach {
            tills.payments.grant(
                tenant,
                it,
                "journal.reverse",
                "journal.post_inter_branch",
                "member.view",
            )
        }
        val clearing = clearingAccount(tenant.id)
        val owed = schema.insertAccount(tenant.id, "2100", "LIABILITY")
        val set =
            approvedMappingSet(
                context.getBean(AccountMappingSetService::class.java),
                tills.payments.ledger(tenant),
                mapOf(
                    AccountRole.SETTLEMENT to tenant.glAccount,
                    AccountRole.PAYOUTS_CLEARING to clearing,
                ),
            )
        val release = roleLeg(1, PostingSide.DEBIT, AccountRole.PAYOUTS_CLEARING)
        tills.approveRule(
            tenant,
            society.today,
            OWED_EVENT,
            listOf(
                release.copy(account = LegAccount.Fixed(owed), amountSource = OWED),
                roleLeg(2, PostingSide.CREDIT, AccountRole.PAYOUTS_CLEARING)
                    .copy(amountSource = OWED),
            ),
        )
        tills.approveRule(
            tenant,
            society.today,
            "PAYOUT_ISSUED",
            listOf(
                release.copy(amountSource = "PAYOUT_CLEARED"),
                roleLeg(2, PostingSide.CREDIT, AccountRole.SETTLEMENT)
                    .copy(amountSource = "PAYOUT_PAID"),
            ),
        )
        return Payer(
            society = society,
            bank = tenant.glAccount,
            clearing = clearing,
            owed = owed,
            mappingSet = set.id,
            officer = tills.payments.outsider(),
        )
    }

    /** An admitted member of [payer] numbered [number], at home in [branch]. */
    fun member(
        payer: Payer,
        number: String,
        branch: UUID = payer.tenant.branch,
    ): UUID = members.member(payer.tenant.id, branch, MemberSchemaFixture.Row(number = number))

    /**
     * Has the product release [amount] to [member] and ask for the payout [reference], as one
     * unit of work.
     */
    @Suppress("LongParameterList") // What a test may choose about a payout, one argument each.
    fun owe(
        payer: Payer,
        member: UUID,
        reference: String,
        amount: String = "1500.50",
        channel: PayoutChannel? = PayoutChannel.BANK,
        branch: UUID = payer.tenant.branch,
        tellerDecides: Boolean = false,
    ): PayoutTicket {
        lateinit var ticket: PayoutTicket
        val money = Money(member, reference, amount, channel, branch, tellerDecides)
        actingFor(payer.tenant.id, payer.officer, branch) {
            context.getBean(PostingTransactions::class.java).execute("Releasing money") {
                val receipt = release(payer, money)
                ticket =
                    context
                        .getBean(PayoutDispatcher::class.java)
                        .dispatch(request(payer, money, receipt.journalEntryId))
                receipt
            }
        }
        return ticket
    }

    /** The debits less the credits of [account] in the whole ledger of [payer]. */
    fun balance(
        payer: Payer,
        account: UUID,
    ): BigDecimal =
        dsl
            .select(
                DSL.coalesce(
                    DSL.sum(
                        DSL
                            .`when`(JOURNAL_LINE.DIRECTION.eq("DEBIT"), JOURNAL_LINE.AMOUNT)
                            .otherwise(JOURNAL_LINE.AMOUNT.neg()),
                    ),
                    BigDecimal.ZERO,
                ),
            ).from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(payer.tenant.id))
            .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(account))
            .fetchSingle()
            .value1()
            .stripTrailingZeros()

    private data class Money(
        val member: UUID,
        val reference: String,
        val amount: String,
        val channel: PayoutChannel?,
        val branch: UUID,
        val tellerDecides: Boolean,
    )

    private fun release(
        payer: Payer,
        money: Money,
    ): PostingReceipt =
        context.getBean(PostingService::class.java).post(
            PostFinancialFactsCommand(
                context = AccountingContext(payer.tenant.id, money.branch, payer.officer),
                source =
                    AccountingSourceReference(
                        sourceModule = TestPayoutSource.MODULE,
                        sourceType = OWED_EVENT,
                        sourceId = money.member,
                        idempotencyKey = "${payer.tenant.id}:${money.reference}",
                    ),
                intent =
                    PostingIntent.Facts(
                        eventCode = OWED_EVENT,
                        facts =
                            listOf(
                                FinancialFact(
                                    OWED,
                                    MonetaryAmount(BigDecimal(money.amount), "KES"),
                                ),
                            ),
                        mappingSetId = payer.mappingSet,
                    ),
                narrative = "Money released",
            ),
        )

    private fun request(
        payer: Payer,
        money: Money,
        journal: UUID,
    ) = PayoutRequest(
        organisationId = payer.tenant.id,
        actorId = payer.officer,
        sourceModule = TestPayoutSource.MODULE,
        sourceReference = money.reference,
        memberId = money.member,
        branchId = money.branch,
        amount = BigDecimal(money.amount),
        currencyCode = "KES",
        channel = money.channel,
        sourceJournalId = journal,
        tellerDecides = money.tellerDecides,
    )

    /** A liability account [code] of [organisation] with a clearing [designation]. */
    fun clearingAccount(
        organisation: UUID,
        code: String = "2090",
        designation: String = "PAYOUTS_CLEARING",
    ): UUID {
        val account = schema.insertAccount(organisation, code, "LIABILITY")
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.DESIGNATION, designation)
            .set(GL_ACCOUNT.BALANCE_WATCH, "CLEARING")
            .where(GL_ACCOUNT.ID.eq(account))
            .execute()
        return account
    }

    private companion object {
        const val OWED_EVENT = "TEST_PAYOUT_OWED"
        const val OWED = "OWED"
    }
}

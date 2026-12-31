package com.finaxis.platform.lending.application.repayment

import com.finaxis.platform.accounting.application.posting.AccountMappingSets
import com.finaxis.platform.accounting.application.posting.PostingReceipt
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.deposits.DepositOffsetDivision
import com.finaxis.platform.deposits.DepositOffsetRequest
import com.finaxis.platform.deposits.DepositOffsets
import com.finaxis.platform.lending.application.accounts.LoanAccount
import com.finaxis.platform.lending.application.accounts.PostedLoanMovement
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.product.LoanProductVersionStore
import com.finaxis.platform.lending.application.security.LoanPledges
import com.finaxis.platform.lending.application.security.PledgedLoan
import com.finaxis.platform.lending.domain.LoanFact
import com.finaxis.platform.lending.domain.LoanParts
import com.finaxis.platform.lending.domain.RepaymentSource
import com.finaxis.platform.shares.ShareOffsetDivision
import com.finaxis.platform.shares.ShareOffsetKind
import com.finaxis.platform.shares.ShareOffsetRequest
import com.finaxis.platform.shares.ShareOffsets
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Why shares may be taken, which only a default or an exit allows (ADR 0064 S5). */
data class SharesTaken(
    val kind: ShareOffsetKind,
    /** The officers who decided on it. */
    val approvingOfficers: Set<UUID>,
)

/** An account of the borrower that shall pay their loan. */
data class LoanOffsetAccount(
    val accountId: UUID,
    /** Set when the account holds shares; without it, it holds money they saved. */
    val shares: SharesTaken? = null,
)

/** A wish to pay a loan with money of the borrower's own account. */
data class AskLoanOffsetCommand(
    val loanId: UUID,
    val account: LoanOffsetAccount,
    val amount: BigDecimal,
    /** When the member was told. */
    val noticeGivenOn: LocalDate,
    val reason: String?,
) {
    override fun toString(): String = "AskLoanOffsetCommand(loanId=$loanId)"
}

/** A request that waits, as `deposits` or `shares` keeps it. */
data class PendingLoanOffset(
    val id: UUID,
    val source: RepaymentSource,
    val memberId: UUID,
    val loanReference: String,
    val amount: BigDecimal,
    /** The deposit account that shall pay; null for shares, which are never pledged. */
    val depositAccountId: UUID? = null,
) {
    override fun toString(): String = "PendingLoanOffset(id=$id)"
}

/**
 * The member's own accounts as payers of a loan (ADR 0069 N12). `deposits` and `shares` keep a
 * request, check it and post it; what is posted there has to be on the loan's own accounts.
 */
@Component
class LoanOffsetSources(
    private val deposits: DepositOffsets,
    private val shares: ShareOffsets,
    private val versions: LoanProductVersionStore,
    private val mappingSets: AccountMappingSets,
    private val pledges: LoanPledges,
) {
    /** Hands the wish [command] of [actorId] about [loan] on; returns the request's id. */
    fun ask(
        loan: LoanAccount,
        command: AskLoanOffsetCommand,
        actorId: UUID,
    ): UUID =
        command.account.shares?.let {
            shares.request(
                ShareOffsetRequest(
                    organisationId = loan.organisationId,
                    actorId = actorId,
                    shareAccountId = command.account.accountId,
                    kind = it.kind,
                    loanReference = loan.id.toString(),
                    amount = command.amount,
                    noticeGivenOn = command.noticeGivenOn,
                    approvingOfficers = it.approvingOfficers,
                    reason = command.reason,
                ),
            )
        } ?: deposits.request(
            DepositOffsetRequest(
                organisationId = loan.organisationId,
                actorId = actorId,
                depositAccountId = command.account.accountId,
                obligationReference = loan.id.toString(),
                amount = command.amount,
                noticeGivenOn = command.noticeGivenOn,
                reason = command.reason,
                pledgeReference = PledgedLoan.of(loan).referenceOn(command.account.accountId),
            ),
        )

    /** The request [id] while it waits, whichever account shall pay, or null. */
    fun pending(
        organisationId: UUID,
        id: UUID,
    ): PendingLoanOffset? =
        deposits.pending(organisationId, id)?.let {
            PendingLoanOffset(
                it.depositOffsetId,
                RepaymentSource.DEPOSITS,
                it.memberId,
                it.obligationReference,
                it.amount,
                it.depositAccountId,
            )
        } ?: shares.pending(organisationId, id)?.let {
            PendingLoanOffset(
                it.shareOffsetId,
                RepaymentSource.SHARES,
                it.memberId,
                it.loanReference,
                it.amount,
            )
        }

    /** Approves [pending], which pays [parts] of [loan]; answers what paid which part. */
    fun approve(
        loan: LoanAccount,
        pending: PendingLoanOffset,
        parts: LoanParts,
        actorId: UUID,
    ): List<OffsetPart> {
        val fees = parts.amountOf(LoanFact.FEES)
        pending.depositAccountId?.let { pledges.lockWith(PledgedLoan.of(loan), it) }
        val (order, receipts) =
            if (pending.source == RepaymentSource.DEPOSITS) {
                BY_DEPOSITS to
                    deposits
                        .approve(
                            loan.organisationId,
                            actorId,
                            pending.id,
                            DepositOffsetDivision(
                                parts.principal,
                                parts.interest,
                                fees,
                                loan.branchId,
                                pending.depositAccountId?.let(PledgedLoan.of(loan)::referenceOn),
                            ),
                        ).receipts
            } else {
                BY_SHARES to
                    shares
                        .approve(
                            loan.organisationId,
                            actorId,
                            pending.id,
                            ShareOffsetDivision(
                                parts.principal,
                                parts.interest,
                                fees,
                                loan.branchId,
                            ),
                        ).receipts
            }
        val paid = order.filter { parts.amountOf(it).signum() > 0 }
        check(paid.size == receipts.size) { "Not every part of the loan was posted." }
        return paid.zip(receipts) { fact, receipt -> posted(loan, fact, receipt) }
    }

    /** The journal of [receipt] in the loan's branch, once it is on the loan's own account. */
    private fun posted(
        loan: LoanAccount,
        fact: LoanFact,
        receipt: PostingReceipt,
    ): OffsetPart {
        val role = ROLES.getValue(fact)
        val setId =
            checkNotNull(versions.find(loan.organisationId, loan.productVersionId))
                .terms.mappingSetId
        val own = mappingSets.accountOf(loan.organisationId, setId, role)
        val credited = mappingSets.accountPosted(loan.organisationId, receipt.journalEntryId, role)
        if (own == null || credited != own) {
            conflict(
                LoanRepaymentErrors.OFFSET_MAPPING_INVALID,
                "The product of the paying account does not credit the accounts of the loan.",
            )
        }
        val journal = receipt.journals.single { it.branchId == loan.branchId }
        return OffsetPart(fact, PostedLoanMovement(journal.journalEntryId, receipt.businessDate))
    }

    private companion object {
        val BY_DEPOSITS = listOf(LoanFact.PRINCIPAL, LoanFact.INTEREST, LoanFact.FEES)
        val BY_SHARES = BY_DEPOSITS.reversed()
        val ROLES =
            mapOf(
                LoanFact.PRINCIPAL to AccountRole.PRINCIPAL,
                LoanFact.INTEREST to AccountRole.INTEREST_RECEIVABLE,
                LoanFact.FEES to AccountRole.FEES_RECEIVABLE,
            )
    }
}

package com.finaxis.platform.deposits.application.term

import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountErrors
import com.finaxis.platform.deposits.application.account.DepositAccountReader
import com.finaxis.platform.deposits.application.account.LockedDepositor
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.DepositProductType
import com.finaxis.platform.deposits.domain.TERM_TYPES
import com.finaxis.platform.deposits.domain.TermInstruction
import org.springframework.stereotype.Component
import java.util.UUID

/** What a member may have done with the money of a term when it ends (ADR 0068 N7). */
@Component
class TermMaturityRules(
    private val reader: DepositAccountReader,
) {
    /** Refuses [maturity] when it does not suit [account] or its [member]. */
    fun requireValid(
        account: DepositAccount,
        member: LockedDepositor,
        maturity: TermMaturity,
    ) {
        val instruction = maturity.instruction
        if (account.productType == DepositProductType.CALL && instruction.rolls) {
            refuse("A call deposit that is called ends; its money is moved or paid.")
        }
        val target = maturity.transferToAccountId
        if ((target != null) != (instruction == TermInstruction.TRANSFER)) {
            refuse("Name the account to move the money to for a transfer, and for nothing else.")
        }
        if (target != null && !takesMoneyOf(account, target)) {
            refuse("The money moves to another savings account of the same member only.")
        }
        if (instruction != TermInstruction.PAY_OUT) {
            if (maturity.signedBy.isNotEmpty()) refuse("Only a payment to the member is signed.")
        } else if (!member.isSignedBy(maturity.signedBy)) {
            invalid(
                DepositAccountErrors.SIGNATORIES_INSUFFICIENT,
                "The signatories named do not satisfy the member's mandate.",
            )
        }
    }

    private fun takesMoneyOf(
        account: DepositAccount,
        targetId: UUID,
    ): Boolean {
        val target =
            reader.account(FamilyScope(account.organisationId, account.family), targetId, null)
        return target != null &&
            target.id != account.id &&
            target.memberId == account.memberId &&
            target.productType !in TERM_TYPES &&
            target.status != DepositAccountStatus.CLOSED
    }

    private fun refuse(detail: String): Nothing =
        invalid(DepositTermErrors.INSTRUCTION_INVALID, detail)
}

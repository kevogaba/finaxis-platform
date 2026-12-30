package com.finaxis.platform.deposits.application.account

import com.finaxis.platform.deposits.DepositPosition
import com.finaxis.platform.deposits.DepositPositions
import com.finaxis.platform.deposits.MemberDepositPositions
import com.finaxis.platform.deposits.PledgeKind
import com.finaxis.platform.deposits.PledgedDeposit
import com.finaxis.platform.deposits.domain.BosaPolicy
import com.finaxis.platform.deposits.domain.DepositAccountStatus
import com.finaxis.platform.deposits.domain.SavingsPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** Answers what a member has with the society, from the accounts and their holds (#590). */
@Service
@Transactional(readOnly = true)
class MemberPositions(
    private val reader: MemberDepositReader,
    private val holds: DepositHoldStore,
) : DepositPositions {
    override fun of(
        organisationId: UUID,
        memberId: UUID,
    ): MemberDepositPositions {
        val pledges = holds.pledgesOf(organisationId, memberId).groupBy { it.depositAccountId }
        val byFamily =
            reader
                .of(organisationId, memberId)
                .map { it.account }
                .filter { it.status != DepositAccountStatus.CLOSED }
                .sortedBy { it.accountNumber }
                .groupBy({ it.family }) { position(it, pledges[it.id].orEmpty()) }
        return MemberDepositPositions(
            bosa = byFamily[BosaPolicy.family].orEmpty(),
            savings = byFamily[SavingsPolicy.family].orEmpty(),
        )
    }

    private fun position(
        account: DepositAccount,
        pledges: List<DepositHold>,
    ) = DepositPosition(
        depositAccountId = account.id,
        depositProductId = account.depositProductId,
        branchId = account.branchId,
        currencyCode = account.currencyCode,
        open = account.status == DepositAccountStatus.OPEN,
        balance = account.ledgerBalance,
        available = account.available.max(BigDecimal.ZERO),
        pledges =
            pledges.map {
                PledgedDeposit(
                    PledgeKind.valueOf(it.kind.name),
                    it.obligationReference,
                    it.amount,
                )
            },
    )
}

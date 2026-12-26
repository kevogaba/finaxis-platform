package com.finaxis.platform.shares.application.query

import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberExits
import com.finaxis.platform.shares.application.account.ShareAccount
import com.finaxis.platform.shares.application.account.ShareAccountErrors
import com.finaxis.platform.shares.application.account.ShareExitStore
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.domain.NomineeParts
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.util.UUID

/** What one nominee is to receive of an account. */
data class NomineePart(
    val relatedPartyId: UUID,
    val percent: BigDecimal,
    val amount: BigDecimal,
)

/** How a dead member's account divides among their nominees. */
data class NomineeDivision(
    val account: ShareAccount,
    /** What is divided: what the account holds and what was already transferred. */
    val total: BigDecimal,
    /** What transfers have taken out since the death was recorded. */
    val transferred: BigDecimal,
    val parts: List<NomineePart>,
) {
    /** What no nominee is named for. */
    val undivided: BigDecimal = total - parts.sumOf { it.amount }
}

/**
 * What each nominee of a dead member is to receive (#561, ADR 0064 S1), so that staff can ask for
 * one transfer each. It moves nothing, and it names nominees by id only. The gate is
 * [ShareAccountQueryService.get]'s.
 */
@Service
class ShareNomineeQueryService(
    private val accounts: ShareAccountQueryService,
    private val exits: MemberExits,
    private val shares: ShareExitStore,
) {
    /** The parts of one account; the same whether or not some are already transferred. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun division(
        actor: ShareActor,
        accountId: UUID,
    ): NomineeDivision {
        val account = accounts.get(actor, accountId).account
        val exit =
            exits.open(account.organisationId, account.memberId)?.takeIf {
                it.kind == MemberExitKind.DECEASED
            } ?: conflict(
                ShareAccountErrors.MEMBER_NOT_DECEASED,
                "No exit of a member who died is under way.",
            )
        val transferred = shares.transferredOutSince(account, exit.recordedAt)
        val total = account.paidAmount + transferred
        val nominees = exits.nominees(account.organisationId, account.memberId)
        val parts = NomineeParts.of(total, nominees.map { it.percent }, account.currencyCode)
        return NomineeDivision(
            account,
            total,
            transferred,
            nominees.zip(parts) { nominee, amount ->
                NomineePart(nominee.relatedPartyId, nominee.percent, amount)
            },
        )
    }
}

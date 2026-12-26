package com.finaxis.platform.shares.application.account

import com.finaxis.platform.member.MemberExitKind
import com.finaxis.platform.member.MemberExits
import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.member.application.policy.SocietyPolicy
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.shares.MemberIndebtedness
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.product.ShareTerms
import com.finaxis.platform.shares.domain.ShareClass
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate

/**
 * What the law, the by-laws and the product's terms ask of a transfer (ADR 0064 D8, S20). It reads
 * no balance: the caller states what it holds locked.
 */
@Component
class ShareTransferRules(
    private val regulations: RegulatoryPolicy,
    private val bylaws: SocietyPolicy,
    private val exits: MemberExits,
    private val lenders: List<MemberIndebtedness>,
) {
    /**
     * Requires that shares of [account] may be transferred at all on [date] under [terms], and
     * returns the months they must have been held first. A member who is leaving may transfer any
     * product, because shares are never paid back (S1), and a dead member's need not have been held
     * for any time.
     */
    fun requireAllowed(
        account: ShareAccount,
        terms: ShareTerms,
        date: LocalDate,
    ): Long {
        val pack = regulations.forTenant(account.organisationId, date).shares
        if (!pack.shareTransferAllowed()) {
            conflict(
                ShareAccountErrors.TRANSFER_NOT_ALLOWED,
                "The regulatory pack does not allow shares to be transferred.",
            )
        }
        val exit = exits.open(account.organisationId, account.memberId)
        if (!terms.transferable && exit == null) {
            conflict(
                ShareAccountErrors.PRODUCT_NOT_TRANSFERABLE,
                "The terms of the product do not allow its shares to be transferred.",
            )
        }
        if (lenders.any { it.isIndebted(account.organisationId, account.memberId) }) {
            conflict(
                ShareAccountErrors.MEMBER_INDEBTED,
                "A member who owes the society may not transfer shares.",
            )
        }
        return if (exit?.kind ==
            MemberExitKind.DECEASED
        ) {
            0
        } else {
            pack.shareTransferMinHoldingMonths()
        }
    }

    /**
     * Requires that a transfer of [amount] leaves [account] with the required shares: for a
     * compulsory product the higher of its minimum and the by-laws' (S4), for a voluntary one its
     * minimum or nothing. A member who is leaving may give up everything.
     */
    fun requireMinimumKept(
        account: ShareAccount,
        status: MemberStandingStatus,
        terms: ShareTerms,
        amount: BigDecimal,
        date: LocalDate,
    ) {
        if (status == MemberStandingStatus.EXITING) return
        val remaining = account.paidAmount - amount
        val kept =
            if (account.shareClass == ShareClass.COMPULSORY) {
                val bylaw = bylaws.forTenant(account.organisationId, date).minimumShareCapital
                remaining >= terms.minimumPaid.max(bylaw.amount)
            } else {
                remaining.signum() == 0 || remaining >= terms.minimumPaid
            }
        if (!kept) {
            conflict(
                ShareAccountErrors.TRANSFER_BELOW_MINIMUM,
                "The member would keep less than the required shares.",
            )
        }
    }
}

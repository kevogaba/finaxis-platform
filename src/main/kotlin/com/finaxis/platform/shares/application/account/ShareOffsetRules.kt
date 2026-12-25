package com.finaxis.platform.shares.application.account

import com.finaxis.platform.member.MemberStandingStatus
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.shares.application.conflict
import com.finaxis.platform.shares.application.invalid
import com.finaxis.platform.shares.application.product.ShareTerms
import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.ShareOffsetKind
import org.springframework.stereotype.Component
import java.time.LocalDate

/** What the law and the product's terms ask of an offset (ADR 0064 S5, D9). */
@Component
class ShareOffsetRules(
    private val regulations: RegulatoryPolicy,
) {
    /** Requires that a request states the debt, the decision and a notice already given. */
    fun requireStated(
        grounds: ShareOffsetGrounds,
        today: LocalDate,
    ) {
        val loanNamed =
            grounds.loanReference.isNotBlank() && grounds.loanReference.length <= MAX_LOAN_REFERENCE
        val decided = grounds.approvingOfficers.size in 1..MAX_OFFICERS
        if (!loanNamed || !decided || grounds.noticeGivenOn.isAfter(today)) {
            invalid(
                ShareAccountErrors.OFFSET_GROUNDS_INVALID,
                "An offset names the loan in 1 to $MAX_LOAN_REFERENCE characters, 1 to " +
                    "$MAX_OFFICERS approving officers and a notice given by the business date.",
            )
        }
    }

    /**
     * Requires that shares of [account] may be set off at all on [today]: at exit only when the
     * member is leaving or has left, otherwise only when the [terms] let the product be seized,
     * which for a compulsory one the regulatory pack has to allow still.
     */
    fun requireAllowed(
        account: ShareAccount,
        kind: ShareOffsetKind,
        member: MemberStandingStatus,
        terms: ShareTerms,
        today: LocalDate,
    ) {
        when (kind) {
            ShareOffsetKind.EXIT_NETTING -> {
                if (member != MemberStandingStatus.EXITING &&
                    member != MemberStandingStatus.EXITED
                ) {
                    conflict(
                        ShareAccountErrors.OFFSET_MEMBER_NOT_LEAVING,
                        "Shares are netted at exit only for a member who is leaving.",
                    )
                }
            }

            ShareOffsetKind.DEFAULT_SEIZURE -> {
                val lawful =
                    account.shareClass != ShareClass.COMPULSORY ||
                        regulations
                            .forTenant(account.organisationId, today)
                            .shares
                            .compulsorySharesSeizable()
                if (!terms.seizableOnDefault || !lawful) {
                    conflict(
                        ShareAccountErrors.NOT_SEIZABLE,
                        "The shares of this product are not seized on default.",
                    )
                }
            }
        }
    }

    /** Requires that the days of notice the regulatory pack asks for have run out by [today]. */
    fun requireNoticeServed(
        offset: ShareOffset,
        today: LocalDate,
    ) {
        val days =
            regulations.forTenant(offset.organisationId, today).shares.shareOffsetNoticeDays()
        if (offset.grounds.noticeGivenOn
                .plusDays(days)
                .isAfter(today)
        ) {
            conflict(
                ShareAccountErrors.OFFSET_NOTICE_RUNNING,
                "The member's notice of the offset has not run out.",
            )
        }
    }

    private companion object {
        const val MAX_LOAN_REFERENCE = 100
        const val MAX_OFFICERS = 20
    }
}

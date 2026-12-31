package com.finaxis.platform.lending.application.insider

import com.finaxis.platform.lending.LendingTenantLookup
import com.finaxis.platform.lending.application.LendingErrors
import com.finaxis.platform.lending.application.conflict
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.requireBusinessDate
import com.finaxis.platform.lending.application.requireWithinAYear
import com.finaxis.platform.lending.domain.InsiderCapacity
import com.finaxis.platform.member.MemberRegisterLookup
import org.springframework.stereotype.Component
import java.util.UUID

/** What an entry of the insider register has to satisfy, at proposal and again at approval. */
@Component
class InsiderChecks(
    private val members: MemberRegisterLookup,
    private val tenants: LendingTenantLookup,
    private val insiders: LoanInsiderStore,
) {
    /**
     * Requires admitted members, a relation exactly for `RELATED`, a start at most one year ahead,
     * and a login of the tenant's staff that no other member has. The start may lie in the past:
     * the register records what already is.
     */
    fun requireAdmissible(
        organisationId: UUID,
        terms: InsiderTerms,
    ) {
        requireRelation(terms)
        requireMember(organisationId, terms.memberId, "member_id")
        terms.relatedToMemberId?.let { requireMember(organisationId, it, "related_to_member_id") }
        val today = tenants.requireBusinessDate(organisationId)
        requireWithinAYear(terms.effectiveFrom, today)
        val login = terms.userAccountId ?: return
        if (!tenants.lockStaffLogin(organisationId, login)) {
            invalid(
                LendingErrors.LOGIN_NOT_STAFF,
                "The login is not one of the organisation's staff.",
                "user_account_id",
            )
        }
        if (insiders.loginOfAnother(organisationId, login, terms.memberId, today)) {
            conflict(LendingErrors.LOGIN_TAKEN, "The login is already linked to another member.")
        }
    }

    private fun requireRelation(terms: InsiderTerms) {
        val related = terms.capacity == InsiderCapacity.RELATED
        val stated = listOf(terms.relatedToMemberId, terms.relationship)
        val fits = if (related) stated.all { it != null } else stated.all { it == null }
        if (!fits) {
            invalid(
                LendingErrors.INSIDER_RELATION_INVALID,
                "The related member and the relationship are stated for RELATED, and for no " +
                    "other capacity.",
                "related_to_member_id",
            )
        }
        if (terms.relatedToMemberId == terms.memberId) {
            invalid(
                LendingErrors.INSIDER_RELATION_INVALID,
                "A member is not related to themselves.",
                "related_to_member_id",
            )
        }
    }

    private fun requireMember(
        organisationId: UUID,
        memberId: UUID,
        field: String,
    ) {
        if (members.find(organisationId, memberId) == null) {
            invalid(
                LendingErrors.MEMBER_NOT_FOUND,
                "The organisation has no such admitted member.",
                field,
            )
        }
    }
}

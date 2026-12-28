package com.finaxis.platform.deposits.application.query

import com.finaxis.platform.accounting.application.subledger.StatementWindowPolicy
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.MissingPermissionException
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.deposits.DepositBranchVisibility
import com.finaxis.platform.deposits.DepositPermissionGuard
import com.finaxis.platform.deposits.application.account.DepositAccount
import com.finaxis.platform.deposits.application.account.DepositAccountFilter
import com.finaxis.platform.deposits.application.account.DepositAccountReader
import com.finaxis.platform.deposits.application.account.WindowBalances
import com.finaxis.platform.deposits.application.invalid
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.unseen
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.member.MemberRegisterLookup
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.LocalDate
import java.util.UUID

/** The days a member's statement covers and which page of each section it shows. */
data class MemberStatementQuery(
    val from: LocalDate,
    val to: LocalDate,
    val page: Int,
    val size: Int,
)

/** An account and what it held before and at the end of a window. */
data class StatedDeposit(
    val account: DepositAccount,
    val balances: WindowBalances,
)

/**
 * What a member holds, a section for each family the caller may read. A family they may not is
 * left out, not shown empty.
 */
data class MemberStatementView(
    val memberId: UUID,
    val sections: Map<FamilyPolicy, DepositPage<StatedDeposit>>,
)

/**
 * The statement of all that one member holds (#594, ADR 0068 D4), with the two families apart.
 * Each section takes its own family's `view` code, tenant-wide or at the accounts' branches; the
 * movements of an account are on its own statement.
 */
@Service
class MemberDepositStatementQueryService(
    private val guard: DepositPermissionGuard,
    private val reader: DepositAccountReader,
    private val register: MemberRegisterLookup,
) {
    /** The accounts of [memberId] by number, with their balances in a window. */
    @GatedRead
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun statement(
        actor: DepositActor,
        memberId: UUID,
        query: MemberStatementQuery,
    ): MemberStatementView {
        val seen =
            FamilyPolicy.all
                .associateWith {
                    guard.branchVisibility(actor.actorId, actor.organisationId, it.accountView)
                }.filterValues { it.restriction?.isEmpty() != true }
        if (seen.isEmpty()) throw MissingPermissionException(FamilyPolicy.all.first().accountView)
        requireValidPage(query.page, query.size)
        if (query.to < query.from) {
            invalid(StatementWindowPolicy.WINDOW_INVALID, "The window ends before it starts.")
        }
        val sections =
            seen.mapValues { (policy, visibility) ->
                section(
                    FamilyScope(actor.organisationId, policy.family),
                    memberId,
                    visibility,
                    query,
                )
            }
        if (sections.values.all { it.totalItems == 0L }) {
            requireSeen(actor, memberId, seen.values)
        }
        return MemberStatementView(memberId, sections)
    }

    private fun section(
        scope: FamilyScope,
        memberId: UUID,
        visibility: DepositBranchVisibility,
        query: MemberStatementQuery,
    ): DepositPage<StatedDeposit> {
        val accounts =
            reader.accounts(
                scope,
                DepositAccountFilter(memberId = memberId),
                visibility.restriction,
                query.page,
                query.size,
            )
        val balances =
            reader.balances(
                scope,
                accounts.items.map { it.id }.toSet(),
                query.from,
                query.to,
            )
        return DepositPage(
            accounts.items.map { StatedDeposit(it, balances.getValue(it.id)) },
            accounts.totalItems,
        )
    }

    /** A member with no account here is told from one the caller may not know of. */
    private fun requireSeen(
        actor: DepositActor,
        memberId: UUID,
        visibilities: Collection<DepositBranchVisibility>,
    ) {
        val home = register.find(actor.organisationId, memberId)?.homeBranchId
        if (home == null || visibilities.none { it.covers(home) }) {
            throw unseen(visibilities.maxBy { it.restriction == null })
        }
    }
}

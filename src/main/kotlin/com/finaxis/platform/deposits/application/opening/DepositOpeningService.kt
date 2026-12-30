package com.finaxis.platform.deposits.application.opening

import com.finaxis.platform.accounting.OpeningBatchDrafts
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.deposits.application.DepositAuditCommands
import com.finaxis.platform.deposits.application.product.DepositPage
import com.finaxis.platform.deposits.application.product.FamilyScope
import com.finaxis.platform.deposits.application.query.DepositActor
import com.finaxis.platform.deposits.domain.FamilyPolicy
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** What one account held when the society moved to Finaxis. */
data class AccountOpeningBalance(
    val memberId: UUID,
    val depositProductId: UUID,
    val amount: BigDecimal,
    /** The account's old number, where a member may have several of the product. */
    val lineReference: String? = null,
    /** What the member agreed to pay each month, where members are asked to. */
    val monthlyAmount: BigDecimal? = null,
    val lastActivityOn: LocalDate? = null,
    /** What the old books owed the account in interest, up to and with the opening date. */
    val accruedInterest: BigDecimal? = null,
    /** The term a fixed or call deposit is in. */
    val term: OpeningTerm? = null,
) {
    /** Whether the line takes the account out of the detail. */
    internal val removes: Boolean get() = amount.signum() == 0

    internal val key get() = OpeningLineKey(depositProductId, memberId, lineReference)

    override fun toString(): String = "AccountOpeningBalance(memberId=$memberId)"
}

/**
 * The detail of a draft opening batch for one family (#591, ADR 0068 N14). It is accounting's
 * draft, so accounting says who may change and read it, and when. No account is opened until the
 * batch is approved.
 */
@Service
class DepositOpeningService(
    private val drafts: OpeningBatchDrafts,
    private val judge: DepositOpeningJudge,
    private val openings: DepositOpeningStore,
    private val auditService: AuditService,
) {
    /**
     * States what the accounts of [lines] held, for [batchId], and returns what the family's whole
     * detail then totals. An account stated before is replaced, an amount of zero takes it out, and
     * every other stays, so a large society states its accounts in parts.
     *
     * All or nothing: a refusal names the first line at fault. The terms of a product may start
     * later than the opening, so none need be in force, but for a fixed or call deposit: its term
     * is held under those in force or, failing them, those approved.
     */
    @Transactional
    fun state(
        actor: DepositActor,
        policy: FamilyPolicy,
        batchId: UUID,
        lines: List<AccountOpeningBalance>,
    ): List<DepositOpeningTotal> {
        val scope = FamilyScope(actor.organisationId, policy.family)
        val openingDate =
            drafts.lockOwnDraft(
                AccountingContext(actor.organisationId, null, actor.actorId),
                batchId,
            )
        val judged = judge.judge(actor.organisationId, policy, lines, openingDate)
        judged.problems.firstOrNull()?.let {
            throw InvalidOperationException(
                it.fault.code,
                it.fault.detail,
                field = "lines[${it.index}]",
            )
        }
        openings.putLines(scope, batchId, lines.map { it.key }, judged.lines, actor.actorId)
        auditService.record(
            DepositAuditCommands.openingStated(actor.actorId, scope, batchId, lines.size),
        )
        return openings.totals(scope, batchId)
    }

    /** A page of the family's detail of [batchId], for whoever may read the batch. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun lines(
        actor: DepositActor,
        policy: FamilyPolicy,
        batchId: UUID,
        page: Int,
        size: Int,
    ): DepositPage<StatedDepositOpening> {
        drafts.requireReadable(actor.organisationId, actor.actorId, batchId)
        requireValidPage(page, size)
        val scope = FamilyScope(actor.organisationId, policy.family)
        return openings.page(scope, batchId, page, size)
    }

    /** What the family's whole detail of [batchId] totals, for whoever may read the batch. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun totals(
        actor: DepositActor,
        policy: FamilyPolicy,
        batchId: UUID,
    ): List<DepositOpeningTotal> {
        drafts.requireReadable(actor.organisationId, actor.actorId, batchId)
        return openings.totals(FamilyScope(actor.organisationId, policy.family), batchId)
    }
}

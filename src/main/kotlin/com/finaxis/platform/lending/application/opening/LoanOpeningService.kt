package com.finaxis.platform.lending.application.opening

import com.finaxis.platform.accounting.OpeningBatchDrafts
import com.finaxis.platform.accounting.domain.AccountingContext
import com.finaxis.platform.common.application.GatedRead
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.web.api.requireValidPage
import com.finaxis.platform.lending.application.LendingAuditCommands
import com.finaxis.platform.lending.application.LendingPage
import com.finaxis.platform.lending.application.invalid
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.domain.LendingAuditActions
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * The old loans of a draft opening batch (#618, ADR 0069 N17). It is accounting's draft, so
 * accounting says who may change and read it, and when. No loan is opened until the batch is
 * approved.
 */
@Service
class LoanOpeningService(
    private val drafts: OpeningBatchDrafts,
    private val judge: LoanOpeningJudge,
    private val openings: LoanOpeningStore,
    private val auditService: AuditService,
) {
    /**
     * States the old loans [lines] for [batchId] and returns what the batch's loans then total. A
     * loan stated before is replaced, a principal of zero takes it out, and every other stays, so
     * a large society states its loans in parts. All or nothing: a refusal names the first line at
     * fault.
     */
    @Transactional
    fun state(
        actor: LendingActor,
        batchId: UUID,
        lines: List<OldLoan>,
    ): List<LoanOpeningTotal> {
        val batch = LoanOpeningBatch(actor.organisationId, batchId)
        val openingDate =
            drafts.lockOwnDraft(
                AccountingContext(actor.organisationId, null, actor.actorId),
                batchId,
            )
        val judged = judge.judge(actor.organisationId, lines, openingDate)
        judged.problems.firstOrNull()?.let {
            invalid(it.fault.code, it.fault.detail, "lines[${it.index}]")
        }
        openings.putLines(batch, lines.map { it.number }, judged.lines, actor.actorId)
        auditService.record(
            LendingAuditCommands.created(
                LendingAuditActions.LOAN_OPENING_STATE,
                actor.actorId,
                batch,
                mapOf("lines" to lines.size),
            ),
        )
        return openings.totals(batch)
    }

    /** A page of the old loans of [batchId], for whoever may read the batch. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun lines(
        actor: LendingActor,
        batchId: UUID,
        page: Int,
        size: Int,
    ): LendingPage<StatedLoanOpening> {
        drafts.requireReadable(actor.organisationId, actor.actorId, batchId)
        requireValidPage(page, size)
        return openings.page(LoanOpeningBatch(actor.organisationId, batchId), page, size)
    }

    /** What the old loans of [batchId] total, for whoever may read the batch. */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    @GatedRead
    fun totals(
        actor: LendingActor,
        batchId: UUID,
    ): List<LoanOpeningTotal> {
        drafts.requireReadable(actor.organisationId, actor.actorId, batchId)
        return openings.totals(LoanOpeningBatch(actor.organisationId, batchId))
    }
}

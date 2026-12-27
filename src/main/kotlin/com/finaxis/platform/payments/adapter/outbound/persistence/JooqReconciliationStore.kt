package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.records.ReconciliationExceptionRecord
import com.finaxis.platform.jooq.tables.references.CASH_TRANSFER
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.RECONCILIATION_EXCEPTION
import com.finaxis.platform.payments.PaymentDeadline
import com.finaxis.platform.payments.application.PaymentPage
import com.finaxis.platform.payments.application.reconciliation.ExceptionSettlement
import com.finaxis.platform.payments.application.reconciliation.ExceptionSubject
import com.finaxis.platform.payments.application.reconciliation.ReconciliationException
import com.finaxis.platform.payments.application.reconciliation.ReconciliationFilter
import com.finaxis.platform.payments.application.reconciliation.ReconciliationStore
import com.finaxis.platform.payments.domain.CashTransferStatus
import com.finaxis.platform.payments.domain.PayoutStatus
import com.finaxis.platform.payments.domain.Reconciled
import com.finaxis.platform.payments.domain.ReconciledKind
import com.finaxis.platform.payments.domain.ReconciliationReason
import com.finaxis.platform.payments.domain.ReconciliationResolution
import com.finaxis.platform.payments.domain.ReconciliationStatus
import com.finaxis.platform.payments.domain.StatementDirection
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.time.LocalDate
import java.util.UUID

/** `reconciliation_exception` (`V121`); tenant-scoped throughout. */
@Component
class JooqReconciliationStore(
    private val dsl: DSLContext,
) : ReconciliationStore {
    /** The partial unique indexes keep one open exception about one thing. */
    override fun open(
        organisationId: UUID,
        subject: ExceptionSubject,
        openedOn: LocalDate,
        deadline: PaymentDeadline,
    ) {
        val row = dsl.newRecord(RECONCILIATION_EXCEPTION)
        row.organisationId = organisationId
        row.reason = subject.reason.name
        row.settlementAccountId = subject.settlementAccountId
        row.statementLineId = subject.lineId
        row.statementImportId = subject.importId
        row.status = ReconciliationStatus.OPEN.name
        row.openedOn = openedOn
        row.resolveBy = deadline.resolveBy
        row.escalateOn = deadline.escalateOn
        row.independenceWaived = false
        subject.record?.let {
            when (it.kind) {
                ReconciledKind.RECEIPT -> row.receiptId = it.id
                ReconciledKind.PAYOUT -> row.payoutInstructionId = it.id
                ReconciledKind.TRANSFER -> row.cashTransferId = it.id
                ReconciledKind.PAYOUT_BATCH -> error("No exception is about a payment file.")
            }
        }
        dsl
            .insertInto(RECONCILIATION_EXCEPTION)
            .set(row)
            .set(RECONCILIATION_EXCEPTION.CREATED_AT, DSL.currentOffsetDateTime())
            .set(RECONCILIATION_EXCEPTION.UPDATED_AT, DSL.currentOffsetDateTime())
            .onConflictDoNothing()
            .execute()
    }

    override fun find(
        organisationId: UUID,
        id: UUID,
        forUpdate: Boolean,
    ): ReconciliationException? {
        val query =
            dsl
                .selectFrom(RECONCILIATION_EXCEPTION)
                .where(RECONCILIATION_EXCEPTION.ORGANISATION_ID.eq(organisationId))
                .and(RECONCILIATION_EXCEPTION.ID.eq(id))
        return (if (forUpdate) query.forUpdate().fetchOne() else query.fetchOne())?.toException()
    }

    override fun list(
        organisationId: UUID,
        filter: ReconciliationFilter,
        page: Int,
        size: Int,
    ): PaymentPage<ReconciliationException> {
        val condition =
            listOfNotNull(
                RECONCILIATION_EXCEPTION.ORGANISATION_ID.eq(organisationId),
                filter.status?.let { RECONCILIATION_EXCEPTION.STATUS.eq(it.name) },
                filter.reason?.let { RECONCILIATION_EXCEPTION.REASON.eq(it.name) },
                filter.settlementAccountId?.let {
                    RECONCILIATION_EXCEPTION.SETTLEMENT_ACCOUNT_ID.eq(it)
                },
                filter.escalated?.let {
                    RECONCILIATION_EXCEPTION.ESCALATED_ON.run { if (it) isNotNull else isNull }
                },
                filter.overdueOn?.let {
                    IS_OPEN.and(RECONCILIATION_EXCEPTION.RESOLVE_BY.lt(it))
                },
            ).reduce(Condition::and)
        return PaymentPage(
            items =
                dsl
                    .selectFrom(RECONCILIATION_EXCEPTION)
                    .where(condition)
                    .orderBy(RECONCILIATION_EXCEPTION.OPENED_ON, RECONCILIATION_EXCEPTION.ID)
                    .limit(size)
                    .offset(page.toLong() * size)
                    .fetch { it.toException() },
            totalItems = dsl.fetchCount(RECONCILIATION_EXCEPTION, condition).toLong(),
        )
    }

    override fun settle(
        exception: ReconciliationException,
        settlement: ExceptionSettlement,
    ): ReconciliationException {
        val now = DSL.currentOffsetDateTime()
        val row =
            dsl
                .update(RECONCILIATION_EXCEPTION)
                .set(RECONCILIATION_EXCEPTION.STATUS, ReconciliationStatus.RESOLVED.name)
                .set(RECONCILIATION_EXCEPTION.RESOLUTION, settlement.resolution.name)
                .set(RECONCILIATION_EXCEPTION.RESOLUTION_JOURNAL_ID, settlement.journalId)
                .set(RECONCILIATION_EXCEPTION.RESOLUTION_NOTE, settlement.note)
                .set(RECONCILIATION_EXCEPTION.INDEPENDENCE_WAIVED, settlement.independenceWaived)
                .set(RECONCILIATION_EXCEPTION.RESOLVED_BY, settlement.by)
                .set(RECONCILIATION_EXCEPTION.RESOLVED_AT, now)
                .set(RECONCILIATION_EXCEPTION.UPDATED_AT, now)
                .set(RECONCILIATION_EXCEPTION.UPDATED_BY, settlement.by)
                .set(
                    RECONCILIATION_EXCEPTION.ROW_VERSION,
                    RECONCILIATION_EXCEPTION.ROW_VERSION.plus(1),
                ).where(RECONCILIATION_EXCEPTION.ORGANISATION_ID.eq(exception.organisationId))
                .and(RECONCILIATION_EXCEPTION.ID.eq(exception.id))
                .and(IS_OPEN)
                .returning()
                .fetchOne()
        return checkNotNull(row) { "The locked exception was not settled." }.toException()
    }

    /** The system marks it, so nobody is named as having updated the row. */
    override fun escalate(
        organisationId: UUID,
        today: LocalDate,
    ): Int =
        dsl
            .update(RECONCILIATION_EXCEPTION)
            .set(RECONCILIATION_EXCEPTION.ESCALATED_ON, today)
            .set(RECONCILIATION_EXCEPTION.UPDATED_AT, DSL.currentOffsetDateTime())
            .setNull(RECONCILIATION_EXCEPTION.UPDATED_BY)
            .set(
                RECONCILIATION_EXCEPTION.ROW_VERSION,
                RECONCILIATION_EXCEPTION.ROW_VERSION.plus(1),
            ).where(RECONCILIATION_EXCEPTION.ORGANISATION_ID.eq(organisationId))
            .and(IS_OPEN)
            .and(RECONCILIATION_EXCEPTION.ESCALATED_ON.isNull)
            .and(RECONCILIATION_EXCEPTION.ESCALATE_ON.lt(today))
            .execute()

    override fun overtaken(
        organisationId: UUID,
    ): Map<ReconciliationException, ReconciliationResolution> {
        val undone =
            DSL.or(
                RECEIPT.REVERSED_AT.isNotNull,
                PAYOUT_INSTRUCTION.STATUS.eq(PayoutStatus.FAILED.name),
                CASH_TRANSFER.STATUS.eq(CashTransferStatus.CANCELLED.name),
            )
        val arrived =
            RECONCILIATION_EXCEPTION.REASON
                .eq(ReconciliationReason.TRANSFER_OVERDUE.name)
                .and(CASH_TRANSFER.STATUS.eq(CashTransferStatus.RECEIVED.name))
        val isShown =
            RECONCILIATION_EXCEPTION.REASON
                .eq(ReconciliationReason.NOT_ON_STATEMENT.name)
                .and(
                    DSL.or(
                        shownIn(ReconciledKind.RECEIPT, StatementDirection.IN),
                        shownIn(ReconciledKind.PAYOUT, StatementDirection.OUT),
                        shownIn(ReconciledKind.TRANSFER, StatementDirection.OUT),
                        shown(
                            ReconciledKind.PAYOUT_BATCH,
                            RECONCILIATION_EXCEPTION.ORGANISATION_ID,
                            PAYOUT_INSTRUCTION.PAYOUT_BATCH_ID,
                            StatementDirection.OUT,
                        ),
                    ),
                )
        val how =
            DSL
                .`when`(arrived.or(isShown), ReconciliationResolution.MATCHED.name)
                .`when`(undone, ReconciliationResolution.REVERSED.name)
        return dsl
            .select(RECONCILIATION_EXCEPTION.asterisk(), how.`as`(HOW))
            .from(RECONCILIATION_EXCEPTION)
            .leftJoin(RECEIPT)
            .on(RECEIPT.ORGANISATION_ID.eq(RECONCILIATION_EXCEPTION.ORGANISATION_ID))
            .and(RECEIPT.ID.eq(RECONCILIATION_EXCEPTION.RECEIPT_ID))
            .leftJoin(PAYOUT_INSTRUCTION)
            .on(PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(RECONCILIATION_EXCEPTION.ORGANISATION_ID))
            .and(PAYOUT_INSTRUCTION.ID.eq(RECONCILIATION_EXCEPTION.PAYOUT_INSTRUCTION_ID))
            .leftJoin(CASH_TRANSFER)
            .on(CASH_TRANSFER.ORGANISATION_ID.eq(RECONCILIATION_EXCEPTION.ORGANISATION_ID))
            .and(CASH_TRANSFER.ID.eq(RECONCILIATION_EXCEPTION.CASH_TRANSFER_ID))
            .where(RECONCILIATION_EXCEPTION.ORGANISATION_ID.eq(organisationId))
            .and(IS_OPEN)
            .and(
                RECONCILIATION_EXCEPTION.REASON.`in`(
                    ReconciliationReason.NOT_ON_STATEMENT.name,
                    ReconciliationReason.TRANSFER_OVERDUE.name,
                ),
            ).and(how.isNotNull)
            .orderBy(RECONCILIATION_EXCEPTION.ID)
            .fetch()
            .associate {
                it.into(RECONCILIATION_EXCEPTION).toException() to
                    ReconciliationResolution.valueOf(it.get(HOW, String::class.java))
            }
    }

    override fun openBalanceException(
        organisationId: UUID,
        accountId: UUID,
    ): ReconciliationException? =
        dsl
            .selectFrom(RECONCILIATION_EXCEPTION)
            .where(RECONCILIATION_EXCEPTION.ORGANISATION_ID.eq(organisationId))
            .and(RECONCILIATION_EXCEPTION.SETTLEMENT_ACCOUNT_ID.eq(accountId))
            .and(IS_OPEN)
            .and(RECONCILIATION_EXCEPTION.REASON.eq(ReconciliationReason.BALANCE_DIFFERS.name))
            .forUpdate()
            .fetchOne()
            ?.toException()

    override fun accountsThatDiffer(organisationId: UUID): List<UUID> =
        dsl
            .select(RECONCILIATION_EXCEPTION.SETTLEMENT_ACCOUNT_ID)
            .from(RECONCILIATION_EXCEPTION)
            .where(RECONCILIATION_EXCEPTION.ORGANISATION_ID.eq(organisationId))
            .and(IS_OPEN)
            .and(RECONCILIATION_EXCEPTION.REASON.eq(ReconciliationReason.BALANCE_DIFFERS.name))
            .fetch { checkNotNull(it.value1()) }

    /** Everybody who posted to the account is accounting's to say. */
    override fun peopleIn(
        exception: ReconciliationException,
        record: Reconciled?,
    ): Set<UUID> =
        dsl
            .resultQuery(
                PEOPLE,
                DSL.value(exception.organisationId),
                DSL.value(exception.id),
                DSL.value(record?.kind?.name),
                DSL.value(record?.id),
            ).fetch { it.get(0, UUID::class.java) }
            .filterNotNull()
            .toSet()

    private fun shownIn(
        kind: ReconciledKind,
        direction: StatementDirection,
    ): Condition =
        shown(
            kind,
            RECONCILIATION_EXCEPTION.ORGANISATION_ID,
            when (kind) {
                ReconciledKind.RECEIPT -> RECONCILIATION_EXCEPTION.RECEIPT_ID
                ReconciledKind.PAYOUT -> RECONCILIATION_EXCEPTION.PAYOUT_INSTRUCTION_ID
                else -> RECONCILIATION_EXCEPTION.CASH_TRANSFER_ID
            },
            direction,
        )

    private fun ReconciliationExceptionRecord.toException() =
        ReconciliationException(
            id = checkNotNull(id),
            organisationId = checkNotNull(organisationId),
            subject =
                ExceptionSubject(
                    reason = ReconciliationReason.valueOf(checkNotNull(reason)),
                    settlementAccountId = checkNotNull(settlementAccountId),
                    lineId = statementLineId,
                    record =
                        receiptId?.let { Reconciled(ReconciledKind.RECEIPT, it) }
                            ?: payoutInstructionId?.let { Reconciled(ReconciledKind.PAYOUT, it) }
                            ?: cashTransferId?.let { Reconciled(ReconciledKind.TRANSFER, it) },
                    importId = statementImportId,
                ),
            status = ReconciliationStatus.valueOf(checkNotNull(status)),
            openedOn = checkNotNull(openedOn),
            resolveBy = resolveBy,
            escalateOn = escalateOn,
            escalatedOn = escalatedOn,
            settlement =
                resolution?.let {
                    ExceptionSettlement(
                        resolution = ReconciliationResolution.valueOf(it),
                        by = resolvedBy,
                        journalId = resolutionJournalId,
                        note = resolutionNote,
                        independenceWaived = checkNotNull(independenceWaived),
                    )
                },
            settledAt = resolvedAt?.toInstant(),
            rowVersion = checkNotNull(rowVersion),
        )

    private companion object {
        const val HOW = "how"
        val IS_OPEN: Condition =
            RECONCILIATION_EXCEPTION.STATUS.eq(ReconciliationStatus.OPEN.name)

        const val PEOPLE =
            """
            WITH about AS (
                SELECT re.organisation_id, re.receipt_id, re.payout_instruction_id,
                       re.cash_transfer_id, NULL::uuid AS payout_batch_id,
                       coalesce(re.statement_import_id, sl.statement_import_id) AS import_id
                FROM public.reconciliation_exception re
                LEFT JOIN public.statement_line sl
                  ON sl.organisation_id = re.organisation_id AND sl.id = re.statement_line_id
                WHERE re.organisation_id = {0} AND re.id = {1}
                UNION ALL
                SELECT {0}, CASE said.kind WHEN 'RECEIPT' THEN said.id END,
                       CASE said.kind WHEN 'PAYOUT' THEN said.id END,
                       CASE said.kind WHEN 'TRANSFER' THEN said.id END,
                       CASE said.kind WHEN 'PAYOUT_BATCH' THEN said.id END, NULL::uuid
                FROM (SELECT {2}::text AS kind, {3}::uuid AS id) said
            )
            SELECT si.created_by
            FROM about a
            JOIN public.statement_import si
              ON si.organisation_id = a.organisation_id AND si.id = a.import_id
            UNION
            SELECT r.created_by
            FROM about a
            JOIN public.receipt r
              ON r.organisation_id = a.organisation_id AND r.id = a.receipt_id
            UNION
            SELECT person
            FROM about a
            JOIN public.receipt_reversal rr
              ON rr.organisation_id = a.organisation_id AND rr.receipt_id = a.receipt_id
            CROSS JOIN LATERAL pg_catalog.unnest(ARRAY[rr.proposed_by, rr.decided_by]) AS person
            UNION
            SELECT person
            FROM about a
            JOIN public.suspense_item i
              ON i.organisation_id = a.organisation_id AND i.receipt_id = a.receipt_id
            JOIN public.suspense_resolution sr
              ON sr.organisation_id = i.organisation_id AND sr.suspense_item_id = i.id
            CROSS JOIN LATERAL pg_catalog.unnest(ARRAY[sr.proposed_by, sr.decided_by]) AS person
            UNION
            SELECT person
            FROM about a
            JOIN public.payout_instruction pi
              ON pi.organisation_id = a.organisation_id
             AND (pi.id = a.payout_instruction_id OR pi.payout_batch_id = a.payout_batch_id)
            LEFT JOIN public.payout_batch pb
              ON pb.organisation_id = pi.organisation_id AND pb.id = pi.payout_batch_id
            CROSS JOIN LATERAL pg_catalog.unnest(ARRAY[
                pi.proposed_by, pi.decided_by, pi.updated_by, pb.proposed_by, pb.decided_by
            ]) AS person
            UNION
            SELECT person
            FROM about a
            JOIN public.cheque c
              ON c.organisation_id = a.organisation_id
             AND (c.receipt_id = a.receipt_id
                  OR c.payout_instruction_id = a.payout_instruction_id)
            CROSS JOIN LATERAL pg_catalog.unnest(ARRAY[c.created_by, c.updated_by]) AS person
            UNION
            SELECT person
            FROM about a
            JOIN public.cash_transfer ct
              ON ct.organisation_id = a.organisation_id AND ct.id = a.cash_transfer_id
            CROSS JOIN LATERAL pg_catalog.unnest(ARRAY[
                ct.proposed_by, ct.decided_by, ct.received_by, ct.cancelled_by
            ]) AS person
            """
    }
}

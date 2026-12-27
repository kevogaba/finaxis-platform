package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.CASH_TRANSFER
import com.finaxis.platform.jooq.tables.references.RECONCILIATION_EXCEPTION
import com.finaxis.platform.jooq.tables.references.STATEMENT_IMPORT
import com.finaxis.platform.jooq.tables.references.STATEMENT_LINE
import com.finaxis.platform.payments.application.reconciliation.ExceptionSubject
import com.finaxis.platform.payments.application.reconciliation.ReconciliationException
import com.finaxis.platform.payments.application.reconciliation.StatementBalance
import com.finaxis.platform.payments.application.reconciliation.StatementComparison
import com.finaxis.platform.payments.application.settlement.SettlementAccount
import com.finaxis.platform.payments.application.statement.StatementImport
import com.finaxis.platform.payments.domain.CashTransferStatus
import com.finaxis.platform.payments.domain.Reconciled
import com.finaxis.platform.payments.domain.ReconciledKind
import com.finaxis.platform.payments.domain.ReconciliationReason
import com.finaxis.platform.payments.domain.ReconciliationResolution
import com.finaxis.platform.payments.domain.ReconciliationStatus
import com.finaxis.platform.payments.domain.StatementImportStatus
import com.finaxis.platform.payments.domain.StatementMatchStatus
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** [StatementComparison] over the statements, their lines and what payments moved. */
@Component
class JooqStatementComparison(
    private val dsl: DSLContext,
) : StatementComparison {
    override fun unshown(
        account: SettlementAccount,
        from: LocalDate?,
        until: LocalDate,
    ): List<Reconciled> =
        dsl
            .resultQuery(
                UNSHOWN,
                DSL.value(account.organisationId),
                DSL.value(account.id),
                DSL.value(from ?: LocalDate.EPOCH),
                DSL.value(until),
            ).fetch {
                Reconciled(
                    ReconciledKind.valueOf(it.get(0, String::class.java)),
                    it.get(1, UUID::class.java),
                )
            }

    override fun overdueTransfers(
        organisationId: UUID,
        today: LocalDate,
    ): List<ExceptionSubject> =
        dsl
            .select(
                CASH_TRANSFER.ID,
                DSL.coalesce(
                    CASH_TRANSFER.TO_SETTLEMENT_ACCOUNT_ID,
                    CASH_TRANSFER.FROM_SETTLEMENT_ACCOUNT_ID,
                ),
            ).from(CASH_TRANSFER)
            .where(CASH_TRANSFER.ORGANISATION_ID.eq(organisationId))
            .and(CASH_TRANSFER.STATUS.eq(CashTransferStatus.SENT.name))
            .and(CASH_TRANSFER.EXPECTED_ON.lt(today))
            .andNotExists(
                DSL
                    .selectOne()
                    .from(RECONCILIATION_EXCEPTION)
                    .where(
                        RECONCILIATION_EXCEPTION.ORGANISATION_ID.eq(CASH_TRANSFER.ORGANISATION_ID),
                    ).and(RECONCILIATION_EXCEPTION.CASH_TRANSFER_ID.eq(CASH_TRANSFER.ID))
                    .and(
                        RECONCILIATION_EXCEPTION.REASON.eq(
                            ReconciliationReason.TRANSFER_OVERDUE.name,
                        ),
                    ),
            ).orderBy(CASH_TRANSFER.ID)
            .fetch {
                ExceptionSubject(
                    reason = ReconciliationReason.TRANSFER_OVERDUE,
                    settlementAccountId = checkNotNull(it.value2()),
                    record = Reconciled(ReconciledKind.TRANSFER, checkNotNull(it.value1())),
                )
            }

    override fun newestBalance(
        organisationId: UUID,
        accountId: UUID,
    ): StatementBalance? =
        dsl
            .select(
                STATEMENT_IMPORT.ID,
                STATEMENT_IMPORT.PERIOD_TO,
                STATEMENT_IMPORT.CLOSING_BALANCE,
                DSL.field(
                    DSL.exists(
                        DSL
                            .selectOne()
                            .from(RECONCILIATION_EXCEPTION)
                            .where(
                                RECONCILIATION_EXCEPTION.ORGANISATION_ID.eq(
                                    STATEMENT_IMPORT.ORGANISATION_ID,
                                ),
                            ).and(
                                RECONCILIATION_EXCEPTION.STATEMENT_IMPORT_ID.eq(
                                    STATEMENT_IMPORT.ID,
                                ),
                            ).and(
                                RECONCILIATION_EXCEPTION.RESOLUTION.eq(
                                    ReconciliationResolution.ACCEPTED.name,
                                ),
                            ),
                    ),
                ),
            ).from(STATEMENT_IMPORT)
            .where(STATEMENT_IMPORT.ORGANISATION_ID.eq(organisationId))
            .and(STATEMENT_IMPORT.SETTLEMENT_ACCOUNT_ID.eq(accountId))
            .and(STATEMENT_IMPORT.CLOSING_BALANCE.isNotNull)
            .orderBy(STATEMENT_IMPORT.PERIOD_TO.desc(), STATEMENT_IMPORT.ID.desc())
            .limit(1)
            .fetchOne {
                StatementBalance(
                    checkNotNull(it.value1()),
                    checkNotNull(it.value2()),
                    checkNotNull(it.value3()),
                    it.value4(),
                )
            }

    override fun knownDifference(
        account: SettlementAccount,
        from: LocalDate?,
        asOf: LocalDate,
    ): BigDecimal =
        checkNotNull(
            dsl
                .resultQuery(
                    KNOWN_DIFFERENCE,
                    DSL.value(account.organisationId),
                    DSL.value(account.id),
                    DSL.value(from ?: LocalDate.EPOCH),
                    DSL.value(asOf),
                ).fetchSingle(0, BigDecimal::class.java),
        )

    override fun unmatchedImports(organisationId: UUID): List<UUID> =
        dsl
            .select(STATEMENT_IMPORT.ID)
            .from(STATEMENT_IMPORT)
            .where(STATEMENT_IMPORT.ORGANISATION_ID.eq(organisationId))
            .and(STATEMENT_IMPORT.STATUS.eq(StatementImportStatus.PARSED.name))
            .orderBy(STATEMENT_IMPORT.PERIOD_TO, STATEMENT_IMPORT.ID)
            .fetch { checkNotNull(it.value1()) }

    override fun lastReconciledDay(exception: ReconciliationException): LocalDate? =
        dsl
            .resultQuery(
                LAST_RECONCILED,
                DSL.value(exception.organisationId),
                DSL.value(exception.id),
            ).fetchSingle(0, LocalDate::class.java)

    /** A line an open exception is about waits for a person, not for another run. */
    override fun concludeIfDone(import: StatementImport) {
        dsl
            .update(STATEMENT_IMPORT)
            .set(STATEMENT_IMPORT.STATUS, StatementImportStatus.MATCHED.name)
            .set(STATEMENT_IMPORT.UPDATED_AT, DSL.currentOffsetDateTime())
            .setNull(STATEMENT_IMPORT.UPDATED_BY)
            .set(STATEMENT_IMPORT.ROW_VERSION, STATEMENT_IMPORT.ROW_VERSION.plus(1))
            .where(STATEMENT_IMPORT.ORGANISATION_ID.eq(import.organisationId))
            .and(STATEMENT_IMPORT.ID.eq(import.id))
            .and(STATEMENT_IMPORT.STATUS.eq(StatementImportStatus.PARSED.name))
            .andNotExists(
                DSL
                    .selectOne()
                    .from(STATEMENT_LINE)
                    .where(STATEMENT_LINE.ORGANISATION_ID.eq(import.organisationId))
                    .and(STATEMENT_LINE.STATEMENT_IMPORT_ID.eq(import.id))
                    .and(STATEMENT_LINE.MATCH_STATUS.eq(StatementMatchStatus.UNMATCHED.name))
                    .andNotExists(
                        DSL
                            .selectOne()
                            .from(RECONCILIATION_EXCEPTION)
                            .where(
                                RECONCILIATION_EXCEPTION.ORGANISATION_ID.eq(
                                    STATEMENT_LINE.ORGANISATION_ID,
                                ),
                            ).and(RECONCILIATION_EXCEPTION.STATEMENT_LINE_ID.eq(STATEMENT_LINE.ID))
                            .and(
                                RECONCILIATION_EXCEPTION.STATUS.eq(ReconciliationStatus.OPEN.name),
                            ),
                    ),
            ).execute()
    }

    override fun reopen(
        organisationId: UUID,
        importId: UUID,
    ): Long =
        dsl
            .update(STATEMENT_IMPORT)
            .set(STATEMENT_IMPORT.STATUS, StatementImportStatus.PARSED.name)
            .set(STATEMENT_IMPORT.UPDATED_AT, DSL.currentOffsetDateTime())
            .set(STATEMENT_IMPORT.ROW_VERSION, STATEMENT_IMPORT.ROW_VERSION.plus(1))
            .where(STATEMENT_IMPORT.ORGANISATION_ID.eq(organisationId))
            .and(STATEMENT_IMPORT.ID.eq(importId))
            .and(
                STATEMENT_IMPORT.STATUS.`in`(
                    StatementImportStatus.PARSED.name,
                    StatementImportStatus.MATCHED.name,
                ),
            ).returning(STATEMENT_IMPORT.ROW_VERSION)
            .fetchOne()
            ?.rowVersion
            .let { checkNotNull(it) { "Only a statement that was read is matched." } }

    private companion object {
        /**
         * A receipt counts on the day the bank gives it, a payout and a transfer on the day the
         * money was posted out. A payout is shown by its own line or by that of its file.
         * One whose line turned out to be another record is missed again.
         */
        const val UNSHOWN =
            """
            SELECT 'RECEIPT' AS kind, r.id, r.value_date AS moved_on
            FROM public.receipt r
            WHERE r.organisation_id = {0} AND r.settlement_account_id = {1}
              AND r.value_date >= {2} AND r.value_date < {3}
              AND r.reversed_at IS NULL
              AND NOT EXISTS (
                  SELECT 1 FROM public.statement_line sl
                  WHERE sl.organisation_id = r.organisation_id AND sl.receipt_id = r.id
                    AND sl.direction = 'IN')
              AND NOT EXISTS (
                  SELECT 1 FROM public.reconciliation_exception re
                  WHERE re.organisation_id = r.organisation_id AND re.receipt_id = r.id
                    AND (re.reason = 'NOT_ON_STATEMENT'
                         OR (re.reason = 'AMOUNT_DIFFERS'
                             AND re.resolution IS DISTINCT FROM 'MATCHED')))
            UNION ALL
            SELECT 'PAYOUT', pi.id, je.posting_date
            FROM public.payout_instruction pi
            JOIN public.journal_entry je
              ON je.organisation_id = pi.organisation_id AND je.id = pi.issue_journal_id
            WHERE pi.organisation_id = {0} AND pi.settlement_account_id = {1}
              AND je.posting_date >= {2} AND je.posting_date < {3}
              AND (pi.status = 'CONFIRMED' OR (pi.status = 'ISSUED' AND pi.channel <> 'CHEQUE'))
              AND NOT EXISTS (
                  SELECT 1 FROM public.statement_line sl
                  WHERE sl.organisation_id = pi.organisation_id AND sl.direction = 'OUT'
                    AND (sl.payout_instruction_id = pi.id
                         OR sl.payout_batch_id = pi.payout_batch_id))
              AND NOT EXISTS (
                  SELECT 1 FROM public.reconciliation_exception re
                  WHERE re.organisation_id = pi.organisation_id
                    AND re.payout_instruction_id = pi.id
                    AND (re.reason = 'NOT_ON_STATEMENT'
                         OR (re.reason = 'AMOUNT_DIFFERS'
                             AND re.resolution IS DISTINCT FROM 'MATCHED')))
            UNION ALL
            SELECT 'TRANSFER', ct.id, je.posting_date
            FROM public.cash_transfer ct
            JOIN public.journal_entry je
              ON je.organisation_id = ct.organisation_id AND je.id = ct.sent_journal_id
            WHERE ct.organisation_id = {0} AND ct.from_settlement_account_id = {1}
              AND je.posting_date >= {2} AND je.posting_date < {3}
              AND ct.status IN ('SENT', 'RECEIVED')
              AND NOT EXISTS (
                  SELECT 1 FROM public.statement_line sl
                  WHERE sl.organisation_id = ct.organisation_id AND sl.cash_transfer_id = ct.id
                    AND sl.direction = 'OUT')
              AND NOT EXISTS (
                  SELECT 1 FROM public.reconciliation_exception re
                  WHERE re.organisation_id = ct.organisation_id AND re.cash_transfer_id = ct.id
                    AND re.reason = 'NOT_ON_STATEMENT')
            ORDER BY moved_on, id
            """

        const val LAST_RECONCILED =
            """
            SELECT pg_catalog.max(done.period_to)
            FROM public.reconciliation_exception re
            LEFT JOIN public.statement_line sl
              ON sl.organisation_id = re.organisation_id AND sl.id = re.statement_line_id
            LEFT JOIN public.statement_import si
              ON si.organisation_id = re.organisation_id AND si.id = re.statement_import_id
            LEFT JOIN public.receipt r
              ON r.organisation_id = re.organisation_id AND r.id = re.receipt_id
            LEFT JOIN public.payout_instruction pi
              ON pi.organisation_id = re.organisation_id AND pi.id = re.payout_instruction_id
            LEFT JOIN public.cash_transfer ct
              ON ct.organisation_id = re.organisation_id AND ct.id = re.cash_transfer_id
            LEFT JOIN public.journal_entry je
              ON je.organisation_id = re.organisation_id
             AND je.id = coalesce(pi.issue_journal_id, ct.sent_journal_id)
            LEFT JOIN public.statement_import done
              ON done.organisation_id = re.organisation_id
             AND done.settlement_account_id = re.settlement_account_id
             AND done.status = 'MATCHED'
             AND done.period_to
                 < least(sl.booked_on, si.period_from, r.value_date, je.posting_date)
            WHERE re.organisation_id = {0} AND re.id = {1}
            """

        const val KNOWN_DIFFERENCE =
            """
            SELECT coalesce(pg_catalog.sum(moved.amount), 0)
            FROM (
                SELECT CASE sl.direction WHEN 'IN' THEN -sl.amount ELSE sl.amount END AS amount
                FROM public.statement_line sl
                WHERE sl.organisation_id = {0} AND sl.settlement_account_id = {1}
                  AND sl.booked_on BETWEEN {2} AND {3}
                UNION ALL
                SELECT CASE sl.direction WHEN 'IN' THEN 1 ELSE -1 END
                           * (sl.amount - coalesce(r.amount, pi.amount, 0))
                FROM public.reconciliation_exception re
                JOIN public.statement_line sl
                  ON sl.organisation_id = re.organisation_id AND sl.id = re.statement_line_id
                LEFT JOIN public.receipt r
                  ON r.organisation_id = re.organisation_id AND r.id = re.receipt_id
                LEFT JOIN public.payout_instruction pi
                  ON pi.organisation_id = re.organisation_id AND pi.id = re.payout_instruction_id
                WHERE re.organisation_id = {0} AND re.settlement_account_id = {1}
                  AND re.resolution = 'JOURNAL_POSTED'
                UNION ALL
                SELECT r.amount
                FROM public.receipt r
                WHERE r.organisation_id = {0} AND r.settlement_account_id = {1}
                  AND r.reversed_at IS NULL
                UNION ALL
                SELECT -part.amount
                FROM public.receipt part
                JOIN public.receipt r
                  ON r.organisation_id = part.organisation_id AND r.id = part.parent_receipt_id
                WHERE r.organisation_id = {0} AND r.settlement_account_id = {1}
                  AND part.reversed_at IS NOT NULL
                UNION ALL
                SELECT -pi.amount
                FROM public.payout_instruction pi
                WHERE pi.organisation_id = {0} AND pi.settlement_account_id = {1}
                  AND pi.status IN ('ISSUED', 'CONFIRMED')
                UNION ALL
                SELECT -ct.amount
                FROM public.cash_transfer ct
                WHERE ct.organisation_id = {0} AND ct.from_settlement_account_id = {1}
                  AND ct.status IN ('SENT', 'RECEIVED')
                UNION ALL
                SELECT ct.amount
                FROM public.cash_transfer ct
                WHERE ct.organisation_id = {0} AND ct.to_settlement_account_id = {1}
                  AND ct.status = 'RECEIVED'
            ) AS moved
            """
    }
}

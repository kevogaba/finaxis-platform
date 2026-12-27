package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.jooq.tables.records.StatementLineRecord
import com.finaxis.platform.jooq.tables.references.CASH_TRANSFER
import com.finaxis.platform.jooq.tables.references.CHEQUE
import com.finaxis.platform.jooq.tables.references.PAYOUT_BATCH
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.RECONCILIATION_EXCEPTION
import com.finaxis.platform.jooq.tables.references.SETTLEMENT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.STATEMENT_LINE
import com.finaxis.platform.jooq.tables.references.SUSPENSE_ITEM
import com.finaxis.platform.jooq.tables.references.SUSPENSE_RESOLUTION
import com.finaxis.platform.payments.application.reconciliation.MatchableLine
import com.finaxis.platform.payments.application.reconciliation.StatementLineMatches
import com.finaxis.platform.payments.application.statement.StatementImport
import com.finaxis.platform.payments.domain.CashTransferStatus
import com.finaxis.platform.payments.domain.ChequeNumbers
import com.finaxis.platform.payments.domain.PayoutBatchStatus
import com.finaxis.platform.payments.domain.PayoutStatus
import com.finaxis.platform.payments.domain.Reconciled
import com.finaxis.platform.payments.domain.ReconciledKind
import com.finaxis.platform.payments.domain.ReconciliationStatus
import com.finaxis.platform.payments.domain.StatementDirection
import com.finaxis.platform.payments.domain.StatementMatchStatus
import com.finaxis.platform.payments.domain.SuspenseResolutionKind
import com.finaxis.platform.payments.domain.SuspenseResolutionStatus
import com.finaxis.platform.payments.domain.SuspenseStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.TableField
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** The column of `statement_line` that names a record of [kind]. */
internal fun lineColumn(kind: ReconciledKind): TableField<StatementLineRecord, UUID?> =
    when (kind) {
        ReconciledKind.RECEIPT -> STATEMENT_LINE.RECEIPT_ID
        ReconciledKind.PAYOUT -> STATEMENT_LINE.PAYOUT_INSTRUCTION_ID
        ReconciledKind.TRANSFER -> STATEMENT_LINE.CASH_TRANSFER_ID
        ReconciledKind.PAYOUT_BATCH -> STATEMENT_LINE.PAYOUT_BATCH_ID
    }

/** That a line going [direction] names the record of [kind] in [id]. */
internal fun shown(
    kind: ReconciledKind,
    organisationId: Field<UUID?>,
    id: Field<UUID?>,
    direction: StatementDirection,
): Condition =
    DSL.exists(
        DSL
            .selectOne()
            .from(STATEMENT_LINE)
            .where(STATEMENT_LINE.ORGANISATION_ID.eq(organisationId))
            .and(lineColumn(kind).eq(id))
            .and(STATEMENT_LINE.DIRECTION.eq(direction.name)),
    )

/** [StatementLineMatches] over `statement_line` and what its lines may be. */
@Component
@Suppress("TooManyFunctions") // One method per query of the port.
class JooqStatementLineMatches(
    private val dsl: DSLContext,
    private val cipher: TenantDataCipher,
) : StatementLineMatches {
    override fun waiting(import: StatementImport): List<UUID> =
        dsl
            .select(STATEMENT_LINE.ID)
            .from(STATEMENT_LINE)
            .where(STATEMENT_LINE.ORGANISATION_ID.eq(import.organisationId))
            .and(STATEMENT_LINE.STATEMENT_IMPORT_ID.eq(import.id))
            .and(STATEMENT_LINE.MATCH_STATUS.eq(StatementMatchStatus.UNMATCHED.name))
            .andNotExists(
                DSL
                    .selectOne()
                    .from(RECONCILIATION_EXCEPTION)
                    .where(
                        RECONCILIATION_EXCEPTION.ORGANISATION_ID.eq(STATEMENT_LINE.ORGANISATION_ID),
                    ).and(RECONCILIATION_EXCEPTION.STATEMENT_LINE_ID.eq(STATEMENT_LINE.ID))
                    .and(RECONCILIATION_EXCEPTION.STATUS.eq(ReconciliationStatus.OPEN.name)),
            ).orderBy(STATEMENT_LINE.LINE_NUMBER)
            .fetch { checkNotNull(it.value1()) }

    override fun find(
        organisationId: UUID,
        lineId: UUID,
        forUpdate: Boolean,
    ): MatchableLine? {
        val query =
            dsl
                .selectFrom(STATEMENT_LINE)
                .where(STATEMENT_LINE.ORGANISATION_ID.eq(organisationId))
                .and(STATEMENT_LINE.ID.eq(lineId))
        return (if (forUpdate) query.forUpdate().fetchOne() else query.fetchOne())?.let { row ->
            MatchableLine(
                id = lineId,
                organisationId = organisationId,
                importId = checkNotNull(row.statementImportId),
                settlementAccountId = checkNotNull(row.settlementAccountId),
                bookedOn = checkNotNull(row.bookedOn),
                valueDate = checkNotNull(row.valueDate),
                direction = StatementDirection.valueOf(checkNotNull(row.direction)),
                amount = checkNotNull(row.amount),
                reference = row.reference,
                text = row.openText(cipher::decryptText),
                status = StatementMatchStatus.valueOf(checkNotNull(row.matchStatus)),
            )
        }
    }

    override fun mark(
        line: MatchableLine,
        status: StatementMatchStatus,
        record: Reconciled?,
    ) {
        val marked =
            dsl
                .update(STATEMENT_LINE)
                .set(STATEMENT_LINE.MATCH_STATUS, status.name)
                .set(STATEMENT_LINE.MATCHED_AT, DSL.currentOffsetDateTime())
        val written =
            (record?.let { marked.set(lineColumn(it.kind), it.id) } ?: marked)
                .where(STATEMENT_LINE.ORGANISATION_ID.eq(line.organisationId))
                .and(STATEMENT_LINE.ID.eq(line.id))
                .and(STATEMENT_LINE.MATCH_STATUS.eq(StatementMatchStatus.UNMATCHED.name))
                .execute()
        check(written == 1) { "The locked statement line was not marked." }
    }

    override fun isShown(
        organisationId: UUID,
        record: Reconciled,
        direction: StatementDirection,
    ): Boolean {
        val named =
            when (record.kind) {
                // A file taken as one amount shows its payouts, and one of them shows the file.
                ReconciledKind.PAYOUT_BATCH -> {
                    STATEMENT_LINE.PAYOUT_BATCH_ID
                        .eq(record.id)
                        .or(
                            STATEMENT_LINE.PAYOUT_INSTRUCTION_ID.`in`(
                                DSL
                                    .select(PAYOUT_INSTRUCTION.ID)
                                    .from(PAYOUT_INSTRUCTION)
                                    .where(PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(organisationId))
                                    .and(PAYOUT_INSTRUCTION.PAYOUT_BATCH_ID.eq(record.id)),
                            ),
                        )
                }

                ReconciledKind.PAYOUT -> {
                    STATEMENT_LINE.PAYOUT_INSTRUCTION_ID
                        .eq(record.id)
                        .or(
                            STATEMENT_LINE.PAYOUT_BATCH_ID.`in`(
                                DSL
                                    .select(PAYOUT_INSTRUCTION.PAYOUT_BATCH_ID)
                                    .from(PAYOUT_INSTRUCTION)
                                    .where(PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(organisationId))
                                    .and(PAYOUT_INSTRUCTION.ID.eq(record.id)),
                            ),
                        )
                }

                else -> {
                    lineColumn(record.kind).eq(record.id)
                }
            }
        return dsl.fetchExists(
            STATEMENT_LINE,
            STATEMENT_LINE.ORGANISATION_ID
                .eq(organisationId)
                .and(named)
                .and(STATEMENT_LINE.DIRECTION.eq(direction.name)),
        )
    }

    override fun payoutNamedBy(line: MatchableLine): UUID? =
        line.reference?.let { reference ->
            payouts(
                line,
                PAYOUT_INSTRUCTION.PAYOUT_NUMBER.eq(reference).or(drawnAs(reference)),
            ).singleOrNull()
        }

    override fun payoutReferencedBy(line: MatchableLine): UUID? =
        line.reference?.let { reference ->
            payouts(
                line,
                DSL
                    .upper(PAYOUT_INSTRUCTION.EXTERNAL_REFERENCE)
                    .eq(reference)
                    .and(PAYOUT_INSTRUCTION.AMOUNT.eq(line.amount)),
            ).singleOrNull()
        }

    override fun transferReferencedBy(line: MatchableLine): UUID? =
        line.reference?.let { reference ->
            dsl
                .select(CASH_TRANSFER.ID)
                .from(CASH_TRANSFER)
                .where(CASH_TRANSFER.ORGANISATION_ID.eq(line.organisationId))
                .and(CASH_TRANSFER.FROM_SETTLEMENT_ACCOUNT_ID.eq(line.settlementAccountId))
                .and(CASH_TRANSFER.STATUS.`in`(LEFT))
                .and(CASH_TRANSFER.EXTERNAL_REFERENCE.eq(reference))
                .and(CASH_TRANSFER.AMOUNT.eq(line.amount))
                .andNot(
                    shown(
                        ReconciledKind.TRANSFER,
                        CASH_TRANSFER.ORGANISATION_ID,
                        CASH_TRANSFER.ID,
                        line.direction,
                    ),
                ).fetch { checkNotNull(it.value1()) }
                .singleOrNull()
        }

    override fun refundReferencedBy(line: MatchableLine): UUID? =
        line.reference?.let { reference ->
            // A member's part of an employer's payment is sent back from where that came to.
            val whole = RECEIPT.`as`("whole")
            dsl
                .selectDistinct(RECEIPT.ID)
                .from(SUSPENSE_RESOLUTION)
                .join(SUSPENSE_ITEM)
                .on(SUSPENSE_ITEM.ORGANISATION_ID.eq(SUSPENSE_RESOLUTION.ORGANISATION_ID))
                .and(SUSPENSE_ITEM.ID.eq(SUSPENSE_RESOLUTION.SUSPENSE_ITEM_ID))
                .join(RECEIPT)
                .on(RECEIPT.ORGANISATION_ID.eq(SUSPENSE_ITEM.ORGANISATION_ID))
                .and(RECEIPT.ID.eq(SUSPENSE_ITEM.RECEIPT_ID))
                .leftJoin(whole)
                .on(whole.ORGANISATION_ID.eq(RECEIPT.ORGANISATION_ID))
                .and(whole.ID.eq(RECEIPT.PARENT_RECEIPT_ID))
                .where(SUSPENSE_RESOLUTION.ORGANISATION_ID.eq(line.organisationId))
                .and(SUSPENSE_RESOLUTION.KIND.eq(SuspenseResolutionKind.REFUND.name))
                .and(SUSPENSE_RESOLUTION.STATUS.eq(SuspenseResolutionStatus.APPROVED.name))
                .and(SUSPENSE_RESOLUTION.REFUND_REFERENCE.eq(reference))
                .and(
                    DSL
                        .coalesce(whole.SETTLEMENT_ACCOUNT_ID, RECEIPT.SETTLEMENT_ACCOUNT_ID)
                        .eq(line.settlementAccountId),
                ).and(RECEIPT.AMOUNT.eq(line.amount))
                .andNot(
                    shown(
                        ReconciledKind.RECEIPT,
                        RECEIPT.ORGANISATION_ID,
                        RECEIPT.ID,
                        line.direction,
                    ),
                ).fetch { checkNotNull(it.value1()) }
                .singleOrNull()
        }

    override fun awaitsTransfer(line: MatchableLine): Boolean =
        dsl.fetchExists(
            CASH_TRANSFER,
            CASH_TRANSFER.ORGANISATION_ID
                .eq(line.organisationId)
                .and(CASH_TRANSFER.TO_SETTLEMENT_ACCOUNT_ID.eq(line.settlementAccountId))
                .and(CASH_TRANSFER.STATUS.eq(CashTransferStatus.SENT.name))
                .and(CASH_TRANSFER.AMOUNT.eq(line.amount)),
        )

    override fun awaitsReturn(
        line: MatchableLine,
        memberId: UUID?,
    ): Boolean =
        dsl.fetchExists(
            PAYOUT_INSTRUCTION,
            PAYOUT_INSTRUCTION.ORGANISATION_ID
                .eq(line.organisationId)
                .and(PAYOUT_INSTRUCTION.SETTLEMENT_ACCOUNT_ID.eq(line.settlementAccountId))
                .and(PAYOUT_INSTRUCTION.STATUS.eq(PayoutStatus.FAILED.name))
                .and(NOT_A_CHEQUE)
                .and(PAYOUT_INSTRUCTION.AMOUNT.eq(line.amount))
                .and(memberId?.let(PAYOUT_INSTRUCTION.MEMBER_ID::eq) ?: DSL.noCondition())
                .andNot(
                    shown(
                        ReconciledKind.PAYOUT,
                        PAYOUT_INSTRUCTION.ORGANISATION_ID,
                        PAYOUT_INSTRUCTION.ID,
                        StatementDirection.IN,
                    ),
                ),
        )

    override fun amountOf(
        organisationId: UUID,
        accountId: UUID,
        record: Reconciled,
        direction: StatementDirection,
    ): BigDecimal? {
        val incoming = direction == StatementDirection.IN
        return when (record.kind) {
            ReconciledKind.RECEIPT -> {
                val refunded = refunded()
                amount(
                    RECEIPT.AMOUNT,
                    RECEIPT.ORGANISATION_ID.eq(organisationId),
                    RECEIPT.ID.eq(record.id),
                    RECEIPT.SETTLEMENT_ACCOUNT_ID.eq(accountId),
                    if (incoming) RECEIPT.REVERSED_AT.isNull.or(refunded) else refunded,
                )
            }

            ReconciledKind.PAYOUT -> {
                amount(
                    PAYOUT_INSTRUCTION.AMOUNT,
                    PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(organisationId),
                    PAYOUT_INSTRUCTION.ID.eq(record.id),
                    PAYOUT_INSTRUCTION.SETTLEMENT_ACCOUNT_ID.eq(accountId),
                    PAYOUT_INSTRUCTION.STATUS.`in`(
                        if (incoming) listOf(PayoutStatus.FAILED.name) else PAID,
                    ),
                    LEFT_OR_CAME_BACK,
                )
            }

            ReconciledKind.TRANSFER -> {
                if (incoming) {
                    amount(
                        CASH_TRANSFER.AMOUNT,
                        CASH_TRANSFER.ORGANISATION_ID.eq(organisationId),
                        CASH_TRANSFER.ID.eq(record.id),
                        CASH_TRANSFER.TO_SETTLEMENT_ACCOUNT_ID.eq(accountId),
                        CASH_TRANSFER.STATUS.eq(CashTransferStatus.RECEIVED.name),
                    )
                } else {
                    amount(
                        CASH_TRANSFER.AMOUNT,
                        CASH_TRANSFER.ORGANISATION_ID.eq(organisationId),
                        CASH_TRANSFER.ID.eq(record.id),
                        CASH_TRANSFER.FROM_SETTLEMENT_ACCOUNT_ID.eq(accountId),
                        CASH_TRANSFER.STATUS.`in`(LEFT),
                    )
                }
            }

            ReconciledKind.PAYOUT_BATCH -> {
                amount(
                    PAYOUT_BATCH.TOTAL_AMOUNT,
                    PAYOUT_BATCH.ORGANISATION_ID.eq(organisationId),
                    PAYOUT_BATCH.ID.eq(record.id),
                    PAYOUT_BATCH.SETTLEMENT_ACCOUNT_ID.eq(accountId),
                    PAYOUT_BATCH.STATUS.`in`(
                        PayoutBatchStatus.EXPORTED.name,
                        PayoutBatchStatus.SETTLED.name,
                    ),
                ).takeUnless { incoming }
            }
        }
    }

    /** Whether the receipt's money was sent back out of suspense. */
    private fun refunded() =
        DSL.exists(
            DSL
                .selectOne()
                .from(SUSPENSE_ITEM)
                .where(SUSPENSE_ITEM.ORGANISATION_ID.eq(RECEIPT.ORGANISATION_ID))
                .and(SUSPENSE_ITEM.RECEIPT_ID.eq(RECEIPT.ID))
                .and(SUSPENSE_ITEM.STATUS.eq(SuspenseStatus.REFUNDED.name)),
        )

    override fun isUndone(
        organisationId: UUID,
        record: Reconciled,
    ): Boolean =
        when (record.kind) {
            ReconciledKind.RECEIPT -> {
                dsl.fetchExists(
                    RECEIPT,
                    RECEIPT.ORGANISATION_ID.eq(organisationId),
                    RECEIPT.ID.eq(record.id),
                    RECEIPT.REVERSED_AT.isNotNull,
                )
            }

            ReconciledKind.PAYOUT -> {
                dsl.fetchExists(
                    PAYOUT_INSTRUCTION,
                    PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(organisationId),
                    PAYOUT_INSTRUCTION.ID.eq(record.id),
                    PAYOUT_INSTRUCTION.STATUS.eq(PayoutStatus.FAILED.name),
                )
            }

            ReconciledKind.TRANSFER -> {
                dsl.fetchExists(
                    CASH_TRANSFER,
                    CASH_TRANSFER.ORGANISATION_ID.eq(organisationId),
                    CASH_TRANSFER.ID.eq(record.id),
                    CASH_TRANSFER.STATUS.eq(CashTransferStatus.CANCELLED.name),
                )
            }

            ReconciledKind.PAYOUT_BATCH -> {
                false
            }
        }

    override fun countedFrom(
        organisationId: UUID,
        accountId: UUID,
    ): LocalDate? =
        dsl
            .select(SETTLEMENT_ACCOUNT.RECONCILED_FROM)
            .from(SETTLEMENT_ACCOUNT)
            .where(SETTLEMENT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(SETTLEMENT_ACCOUNT.ID.eq(accountId))
            .fetchOne { it.value1() }

    /** Payouts out of the account of [line] that left it, or left and failed. */
    private fun payouts(
        line: MatchableLine,
        condition: Condition,
    ): List<UUID> =
        dsl
            .select(PAYOUT_INSTRUCTION.ID)
            .from(PAYOUT_INSTRUCTION)
            .where(PAYOUT_INSTRUCTION.ORGANISATION_ID.eq(line.organisationId))
            .and(PAYOUT_INSTRUCTION.SETTLEMENT_ACCOUNT_ID.eq(line.settlementAccountId))
            .and(
                PAYOUT_INSTRUCTION.STATUS.`in`(
                    if (line.direction == StatementDirection.IN) {
                        listOf(PayoutStatus.FAILED.name)
                    } else {
                        PAID
                    },
                ),
            ).and(LEFT_OR_CAME_BACK)
            .and(condition)
            .andNot(
                shown(
                    ReconciledKind.PAYOUT,
                    PAYOUT_INSTRUCTION.ORGANISATION_ID,
                    PAYOUT_INSTRUCTION.ID,
                    line.direction,
                ),
            ).andNot(
                shown(
                    ReconciledKind.PAYOUT_BATCH,
                    PAYOUT_INSTRUCTION.ORGANISATION_ID,
                    PAYOUT_INSTRUCTION.PAYOUT_BATCH_ID,
                    line.direction,
                ),
            ).fetch { checkNotNull(it.value1()) }

    /** Payouts whose cheque has the number the bank shows, with or without leading zeros. */
    private fun drawnAs(reference: String): Condition =
        ChequeNumbers.significant(reference)?.let { number ->
            DSL.exists(
                DSL
                    .selectOne()
                    .from(CHEQUE)
                    .where(CHEQUE.ORGANISATION_ID.eq(PAYOUT_INSTRUCTION.ORGANISATION_ID))
                    .and(CHEQUE.PAYOUT_INSTRUCTION_ID.eq(PAYOUT_INSTRUCTION.ID))
                    .and(DSL.ltrim(CHEQUE.CHEQUE_NUMBER, "0").eq(number)),
            )
        } ?: DSL.falseCondition()

    private fun amount(
        field: TableField<*, BigDecimal?>,
        vararg conditions: Condition,
    ): BigDecimal? =
        dsl
            .select(field)
            .from(field.table)
            .where(*conditions)
            .fetchOne { it.value1() }

    private companion object {
        /** A cheque that was cancelled never left the account, so it never comes back either. */
        val NOT_A_CHEQUE: Condition =
            PAYOUT_INSTRUCTION.CHANNEL.ne(PayoutChannel.CHEQUE.name)
        val LEFT_OR_CAME_BACK: Condition =
            NOT_A_CHEQUE.or(PAYOUT_INSTRUCTION.STATUS.ne(PayoutStatus.FAILED.name))

        /** A payout that failed left the account all the same, if only for a while. */
        val PAID =
            listOf(
                PayoutStatus.ISSUED.name,
                PayoutStatus.CONFIRMED.name,
                PayoutStatus.FAILED.name,
            )
        val LEFT = listOf(CashTransferStatus.SENT.name, CashTransferStatus.RECEIVED.name)
    }
}

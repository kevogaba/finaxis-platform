package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.CASH_TRANSFER
import com.finaxis.platform.jooq.tables.references.CHECKOFF_REMITTANCE
import com.finaxis.platform.jooq.tables.references.DAY_END_CARRY_FORWARD
import com.finaxis.platform.jooq.tables.references.PAYOUT_BATCH
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.RECONCILIATION_EXCEPTION
import com.finaxis.platform.jooq.tables.references.SETTLEMENT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.STATEMENT_IMPORT
import com.finaxis.platform.jooq.tables.references.SUSPENSE_ITEM
import com.finaxis.platform.payments.application.dayend.CarriedKind
import com.finaxis.platform.payments.application.dayend.CarriedSubject
import com.finaxis.platform.payments.application.dayend.LimitedAccount
import com.finaxis.platform.payments.application.dayend.PaymentsDayEndReader
import com.finaxis.platform.payments.application.dayend.PaymentsOpen
import com.finaxis.platform.payments.application.dayend.ReceiptsClearing
import com.finaxis.platform.payments.domain.CashTransferStatus
import com.finaxis.platform.payments.domain.CheckoffRemittanceStatus
import com.finaxis.platform.payments.domain.PayoutBatchStatus
import com.finaxis.platform.payments.domain.ReceiptStatus
import com.finaxis.platform.payments.domain.ReconciliationStatus
import com.finaxis.platform.payments.domain.SettlementAccountStatus
import com.finaxis.platform.payments.domain.StatementImportStatus
import com.finaxis.platform.payments.domain.SuspenseStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.Table
import org.jooq.TableField
import org.jooq.impl.DSL
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Reads what the end of a day depends on, in one query for all the counts. */
@Component
class JooqPaymentsDayEnd(
    private val dsl: DSLContext,
) : PaymentsDayEndReader {
    override fun open(
        organisationId: UUID,
        businessDate: LocalDate,
    ): PaymentsOpen {
        val transfers =
            count(
                CASH_TRANSFER,
                CASH_TRANSFER.ORGANISATION_ID.eq(organisationId),
                CASH_TRANSFER.STATUS.eq(CashTransferStatus.PENDING.name),
            )
        val batches =
            count(
                PAYOUT_BATCH,
                PAYOUT_BATCH.ORGANISATION_ID.eq(organisationId),
                PAYOUT_BATCH.STATUS.eq(PayoutBatchStatus.PENDING.name),
            )
        val remittances =
            count(
                CHECKOFF_REMITTANCE,
                CHECKOFF_REMITTANCE.ORGANISATION_ID.eq(organisationId),
                CHECKOFF_REMITTANCE.STATUS.eq(CheckoffRemittanceStatus.APPROVED.name),
            )
        val (statements, suspense, exceptions) =
            CarriedKind.entries.map { kind ->
                count(kind.table(), unexplained(organisationId, kind, businessDate))
            }
        return dsl
            .select(transfers, batches, remittances, statements, suspense, exceptions)
            .fetchSingle {
                PaymentsOpen(
                    pendingTransfers = it.get(transfers).toLong(),
                    pendingBatches = it.get(batches).toLong(),
                    creditingRemittances = it.get(remittances).toLong(),
                    statementsDue = it.get(statements).toLong(),
                    overdueSuspense = it.get(suspense).toLong(),
                    overdueExceptions = it.get(exceptions).toLong(),
                )
            }
    }

    override fun receiptsClearing(organisationId: UUID): ReceiptsClearing? {
        val account =
            dsl
                .resultQuery(CLEARING_ACCOUNT, DSL.value(organisationId))
                .fetchOne(0, UUID::class.java) ?: return null
        val credited = RECEIPT.`as`("credited")
        val shared =
            DSL
                .select(DSL.coalesce(DSL.sum(credited.AMOUNT), BigDecimal.ZERO))
                .from(credited)
                .where(credited.ORGANISATION_ID.eq(RECEIPT.ORGANISATION_ID))
                .and(credited.PARENT_RECEIPT_ID.eq(RECEIPT.ID))
                .asField<BigDecimal>()
        val waiting =
            dsl
                .select(DSL.coalesce(DSL.sum(RECEIPT.AMOUNT.minus(shared)), BigDecimal.ZERO))
                .from(RECEIPT)
                .where(RECEIPT.ORGANISATION_ID.eq(organisationId))
                .and(RECEIPT.STATUS.`in`(ReceiptStatus.UNCLEARED.name, ReceiptStatus.SPLIT.name))
                .fetchSingle()
                .value1()
        return ReceiptsClearing(account, waiting)
    }

    override fun limitedAccounts(organisationId: UUID): List<LimitedAccount> =
        dsl
            .select(
                SETTLEMENT_ACCOUNT.GL_ACCOUNT_ID,
                SETTLEMENT_ACCOUNT.FLOAT_MINIMUM,
                SETTLEMENT_ACCOUNT.FLOAT_MAXIMUM,
            ).from(SETTLEMENT_ACCOUNT)
            .where(SETTLEMENT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
            .and(SETTLEMENT_ACCOUNT.STATUS.eq(SettlementAccountStatus.APPROVED.name))
            .and(
                SETTLEMENT_ACCOUNT.FLOAT_MINIMUM.isNotNull
                    .or(SETTLEMENT_ACCOUNT.FLOAT_MAXIMUM.isNotNull),
            ).fetch { LimitedAccount(checkNotNull(it.value1()), it.value2(), it.value3()) }

    private fun count(
        table: Table<*>,
        vararg conditions: Condition,
    ): Field<Int> =
        DSL
            .selectCount()
            .from(table)
            .where(conditions.asList())
            .asField()

    private companion object {
        const val CLEARING_ACCOUNT =
            "SELECT ga.id FROM public.gl_account ga WHERE ga.organisation_id = {0} " +
                "AND ga.designation = 'RECEIPTS_CLEARING' AND ga.status <> 'CANCELLED'"
    }
}

/** The table a subject of this kind is a row of. */
internal fun CarriedKind.table(): Table<*> =
    when (this) {
        CarriedKind.STATEMENT -> SETTLEMENT_ACCOUNT
        CarriedKind.SUSPENSE_ITEM -> SUSPENSE_ITEM
        CarriedKind.RECONCILIATION_EXCEPTION -> RECONCILIATION_EXCEPTION
    }

/** The column of a carry-forward that names a subject of this kind. */
internal fun CarriedKind.column(): TableField<*, UUID?> =
    when (this) {
        CarriedKind.STATEMENT -> DAY_END_CARRY_FORWARD.SETTLEMENT_ACCOUNT_ID
        CarriedKind.SUSPENSE_ITEM -> DAY_END_CARRY_FORWARD.SUSPENSE_ITEM_ID
        CarriedKind.RECONCILIATION_EXCEPTION -> DAY_END_CARRY_FORWARD.RECONCILIATION_EXCEPTION_ID
    }

/** Whether [subject] stops [businessDate] from ending; null when the tenant has no such row. */
internal fun DSLContext.stops(
    organisationId: UUID,
    subject: CarriedSubject,
    businessDate: LocalDate,
): Boolean? =
    select(DSL.field(unexplained(organisationId, subject.kind, businessDate)))
        .from(subject.kind.table())
        .where(
            when (subject.kind) {
                CarriedKind.STATEMENT -> {
                    SETTLEMENT_ACCOUNT.ORGANISATION_ID
                        .eq(organisationId)
                        .and(SETTLEMENT_ACCOUNT.ID.eq(subject.id))
                }

                CarriedKind.SUSPENSE_ITEM -> {
                    SUSPENSE_ITEM.ORGANISATION_ID
                        .eq(organisationId)
                        .and(SUSPENSE_ITEM.ID.eq(subject.id))
                }

                CarriedKind.RECONCILIATION_EXCEPTION -> {
                    RECONCILIATION_EXCEPTION.ORGANISATION_ID
                        .eq(organisationId)
                        .and(RECONCILIATION_EXCEPTION.ID.eq(subject.id))
                }
            },
        ).fetchOne { it.value1() ?: false }

/** The rows of [kind] that are late at the end of [businessDate] and that no reason covers. */
private fun unexplained(
    organisationId: UUID,
    kind: CarriedKind,
    businessDate: LocalDate,
): Condition {
    val (id, late) =
        when (kind) {
            CarriedKind.STATEMENT -> {
                SETTLEMENT_ACCOUNT.ID to statementMissing(organisationId, businessDate)
            }

            CarriedKind.SUSPENSE_ITEM -> {
                SUSPENSE_ITEM.ID to
                    SUSPENSE_ITEM.ORGANISATION_ID
                        .eq(organisationId)
                        .and(SUSPENSE_ITEM.STATUS.eq(SuspenseStatus.OPEN.name))
                        .and(SUSPENSE_ITEM.RESOLVE_BY.lt(businessDate))
            }

            CarriedKind.RECONCILIATION_EXCEPTION -> {
                RECONCILIATION_EXCEPTION.ID to
                    RECONCILIATION_EXCEPTION.ORGANISATION_ID
                        .eq(organisationId)
                        .and(RECONCILIATION_EXCEPTION.STATUS.eq(ReconciliationStatus.OPEN.name))
                        .and(RECONCILIATION_EXCEPTION.RESOLVE_BY.lt(businessDate))
            }
        }
    return late.andNotExists(
        DSL
            .selectOne()
            .from(DAY_END_CARRY_FORWARD)
            .where(DAY_END_CARRY_FORWARD.ORGANISATION_ID.eq(organisationId))
            .and(DAY_END_CARRY_FORWARD.BUSINESS_DATE.eq(businessDate))
            .and(kind.column().eq(id)),
    )
}

private fun statementMissing(
    organisationId: UUID,
    businessDate: LocalDate,
): Condition =
    SETTLEMENT_ACCOUNT.ORGANISATION_ID
        .eq(organisationId)
        .and(SETTLEMENT_ACCOUNT.STATUS.eq(SettlementAccountStatus.APPROVED.name))
        .and(SETTLEMENT_ACCOUNT.STATEMENT_EXPECTED.isTrue)
        .andNotExists(
            DSL
                .selectOne()
                .from(STATEMENT_IMPORT)
                .where(STATEMENT_IMPORT.ORGANISATION_ID.eq(organisationId))
                .and(STATEMENT_IMPORT.SETTLEMENT_ACCOUNT_ID.eq(SETTLEMENT_ACCOUNT.ID))
                .and(
                    STATEMENT_IMPORT.STATUS.`in`(
                        StatementImportStatus.PARSED.name,
                        StatementImportStatus.MATCHED.name,
                    ),
                ).and(STATEMENT_IMPORT.PERIOD_FROM.le(businessDate))
                .and(STATEMENT_IMPORT.PERIOD_TO.ge(businessDate)),
        )

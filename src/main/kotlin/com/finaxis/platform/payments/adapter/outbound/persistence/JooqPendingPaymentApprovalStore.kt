package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.payments.PayoutChannel
import com.finaxis.platform.jooq.tables.references.CASH_TRANSFER
import com.finaxis.platform.jooq.tables.references.CHECKOFF_CYCLE
import com.finaxis.platform.jooq.tables.references.CHECKOFF_REMITTANCE
import com.finaxis.platform.jooq.tables.references.MEMBER_PAYOUT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.PAYOUT_BATCH
import com.finaxis.platform.jooq.tables.references.PAYOUT_INSTRUCTION
import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.RECEIPT_REVERSAL
import com.finaxis.platform.jooq.tables.references.SETTLEMENT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SUSPENSE_ITEM
import com.finaxis.platform.jooq.tables.references.SUSPENSE_RESOLUTION
import com.finaxis.platform.jooq.tables.references.TELLER_APPROVAL
import com.finaxis.platform.jooq.tables.references.TILL
import com.finaxis.platform.jooq.tables.references.TILL_SESSION
import com.finaxis.platform.member.MemberHomeBranches
import com.finaxis.platform.payments.application.approval.PaymentApprovalFilter
import com.finaxis.platform.payments.application.approval.PaymentApprovalType
import com.finaxis.platform.payments.application.approval.PendingPaymentApproval
import com.finaxis.platform.payments.application.approval.PendingPaymentApprovalStore
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.JSONB
import org.jooq.Record
import org.jooq.Select
import org.jooq.Table
import org.jooq.impl.DSL
import org.jooq.impl.SQLDataType
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Reads what waits for a decision in payments as one `UNION ALL`, a branch for each type asked for.
 * Every branch goes through [waiting], which holds the one rule of whose requests they are and
 * where, and the page and the counts read the same union, so they cannot disagree.
 */
@Component
class JooqPendingPaymentApprovalStore(
    private val dsl: DSLContext,
    private val homeBranches: MemberHomeBranches,
) : PendingPaymentApprovalStore {
    private val sources: Map<PaymentApprovalType, Source> =
        mapOf(
            PaymentApprovalType.TELLER_APPROVAL to tellerApprovals(),
            PaymentApprovalType.TILL_VARIANCE to variances(),
            PaymentApprovalType.CASH_TRANSFER to cashTransfers(),
            PaymentApprovalType.TREASURY_TRANSFER to treasuryTransfers(),
            PaymentApprovalType.RECEIPT_REVERSAL to reversals(),
            PaymentApprovalType.SUSPENSE_RESOLUTION to resolutions(),
            PaymentApprovalType.PAYOUT to payouts(),
            PaymentApprovalType.PAYOUT_BATCH to batches(),
            PaymentApprovalType.CHECKOFF_REMITTANCE to remittances(),
            PaymentApprovalType.SETTLEMENT_ACCOUNT to settlementAccounts(),
        )

    override fun page(
        filter: PaymentApprovalFilter,
        page: Int,
        size: Int,
    ): List<PendingPaymentApproval> =
        dsl
            .select(COLUMNS)
            .from(union(filter))
            .orderBy(
                DSL
                    .case_()
                    .`when`(TYPE.eq(PaymentApprovalType.TELLER_APPROVAL.name), DSL.inline(0))
                    .otherwise(DSL.inline(1)),
                REQUESTED_AT,
                TYPE,
                RECORD_ID,
            ).limit(size)
            .offset(page.toLong() * size)
            .fetch { it.toPending() }

    override fun counts(filter: PaymentApprovalFilter): Map<PaymentApprovalType, Long> =
        dsl
            .select(TYPE, DSL.count())
            .from(union(filter))
            .groupBy(TYPE)
            .fetch()
            .associate { PaymentApprovalType.valueOf(it.value1()) to it.value2().toLong() }

    private fun union(filter: PaymentApprovalFilter): Table<Record> =
        filter.types.keys
            .map { type ->
                val source =
                    when (type) {
                        PaymentApprovalType.MEMBER_PAYOUT_ACCOUNT -> {
                            payoutAccounts(filter.organisationId)
                        }

                        else -> {
                            sources.getValue(type)
                        }
                    }
                waiting(type, source, filter)
            }.reduce { all, next -> all.unionAll(next) }
            .asTable("waiting")

    private fun waiting(
        type: PaymentApprovalType,
        source: Source,
        filter: PaymentApprovalFilter,
    ): Select<Record> {
        val requester = source.requestedBy.coerce(UUID::class.java)
        val branches = filter.types.getValue(type)
        return dsl
            .select(
                listOf(
                    DSL.inline(type.name).`as`(TYPE),
                    source.record.uuid("id").`as`(RECORD_ID),
                    source.parentId.`as`(PARENT_ID),
                    source.label.cast(SQLDataType.CLOB).`as`(LABEL),
                    source.memberId.`as`(MEMBER_ID),
                    source.employerId.`as`(EMPLOYER_ID),
                    source.branchId.`as`(BRANCH_ID),
                    source.amount.`as`(AMOUNT),
                    source.currency.`as`(CURRENCY),
                    requester.`as`(REQUESTED_BY),
                    source.requestedAt.`as`(REQUESTED_AT),
                ),
            ).from(source.from)
            .where(source.record.uuid("organisation_id").eq(filter.organisationId))
            .and(source.waits)
            .and(
                if (filter.own) {
                    requester.eq(filter.actorId)
                } else {
                    requester.isDistinctFrom(filter.actorId)
                },
            ).and(source.neverBy?.isDistinctFrom(filter.actorId) ?: DSL.noCondition())
            .and(branches?.let(source.branchId::`in`) ?: DSL.noCondition())
            .and(filter.branchId?.let(source.branchId::eq) ?: DSL.noCondition())
    }

    private fun tellerApprovals() =
        Source(
            record = TELLER_APPROVAL,
            from =
                TELLER_APPROVAL
                    .join(TILL_SESSION)
                    .on(TILL_SESSION.ORGANISATION_ID.eq(TELLER_APPROVAL.ORGANISATION_ID))
                    .and(TILL_SESSION.ID.eq(TELLER_APPROVAL.TILL_SESSION_ID))
                    .join(TILL)
                    .on(TILL.ORGANISATION_ID.eq(TILL_SESSION.ORGANISATION_ID))
                    .and(TILL.ID.eq(TILL_SESSION.TILL_ID)),
            waits = TELLER_APPROVAL.STATUS.eq(PENDING),
            requestedBy = TELLER_APPROVAL.PROPOSED_BY,
            requestedAt = TELLER_APPROVAL.PROPOSED_AT,
            label = TILL.NAME,
            memberId = TELLER_APPROVAL.MEMBER_ID,
            branchId = TILL.BRANCH_ID,
            amount = TELLER_APPROVAL.AMOUNT,
            currency = TELLER_APPROVAL.CURRENCY_CODE,
        )

    /** A count writes the session once, so its last change is when it was counted. */
    private fun variances() =
        Source(
            record = TILL_SESSION,
            from =
                TILL_SESSION
                    .join(TILL)
                    .on(TILL.ORGANISATION_ID.eq(TILL_SESSION.ORGANISATION_ID))
                    .and(TILL.ID.eq(TILL_SESSION.TILL_ID)),
            waits = TILL_SESSION.VARIANCE_STATUS.eq(PENDING),
            requestedBy = TILL_SESSION.TELLER_USER_ID,
            requestedAt = TILL_SESSION.UPDATED_AT,
            label = TILL.NAME,
            parentId = TILL.ID,
            branchId = TILL.BRANCH_ID,
            amount = TILL_SESSION.VARIANCE,
            currency = TILL.CURRENCY_CODE,
        )

    private fun cashTransfers() =
        Source(
            record = CASH_TRANSFER,
            from =
                CASH_TRANSFER
                    .join(FROM_TILL)
                    .on(FROM_TILL.ORGANISATION_ID.eq(CASH_TRANSFER.ORGANISATION_ID))
                    .and(FROM_TILL.ID.eq(CASH_TRANSFER.FROM_TILL_ID))
                    .join(TO_TILL)
                    .on(TO_TILL.ORGANISATION_ID.eq(CASH_TRANSFER.ORGANISATION_ID))
                    .and(TO_TILL.ID.eq(CASH_TRANSFER.TO_TILL_ID)),
            waits = CASH_TRANSFER.STATUS.eq(PENDING),
            requestedBy = CASH_TRANSFER.PROPOSED_BY,
            requestedAt = CASH_TRANSFER.PROPOSED_AT,
            label = between(FROM_TILL.NAME, TO_TILL.NAME),
            branchId = FROM_TILL.BRANCH_ID,
            amount = CASH_TRANSFER.AMOUNT,
            currency = FROM_TILL.CURRENCY_CODE,
        )

    /** The branch is where the money leaves, as the decision itself reads it. */
    private fun treasuryTransfers() =
        Source(
            record = CASH_TRANSFER,
            from =
                CASH_TRANSFER
                    .leftJoin(FROM_TILL)
                    .on(FROM_TILL.ORGANISATION_ID.eq(CASH_TRANSFER.ORGANISATION_ID))
                    .and(FROM_TILL.ID.eq(CASH_TRANSFER.FROM_TILL_ID))
                    .leftJoin(TO_TILL)
                    .on(TO_TILL.ORGANISATION_ID.eq(CASH_TRANSFER.ORGANISATION_ID))
                    .and(TO_TILL.ID.eq(CASH_TRANSFER.TO_TILL_ID))
                    .leftJoin(FROM_ACCOUNT)
                    .on(FROM_ACCOUNT.ORGANISATION_ID.eq(CASH_TRANSFER.ORGANISATION_ID))
                    .and(FROM_ACCOUNT.ID.eq(CASH_TRANSFER.FROM_SETTLEMENT_ACCOUNT_ID))
                    .leftJoin(TO_ACCOUNT)
                    .on(TO_ACCOUNT.ORGANISATION_ID.eq(CASH_TRANSFER.ORGANISATION_ID))
                    .and(TO_ACCOUNT.ID.eq(CASH_TRANSFER.TO_SETTLEMENT_ACCOUNT_ID)),
            waits =
                CASH_TRANSFER.STATUS
                    .eq(PENDING)
                    .and(FROM_ACCOUNT.ID.isNotNull.or(TO_ACCOUNT.ID.isNotNull)),
            requestedBy = CASH_TRANSFER.PROPOSED_BY,
            requestedAt = CASH_TRANSFER.PROPOSED_AT,
            label =
                between(
                    DSL.coalesce(FROM_TILL.NAME, FROM_ACCOUNT.NAME),
                    DSL.coalesce(TO_TILL.NAME, TO_ACCOUNT.NAME),
                ),
            branchId = DSL.coalesce(FROM_TILL.BRANCH_ID, FROM_ACCOUNT.BRANCH_ID),
            amount = CASH_TRANSFER.AMOUNT,
            currency = DSL.coalesce(FROM_TILL.CURRENCY_CODE, FROM_ACCOUNT.CURRENCY_CODE),
        )

    /** Whoever recorded the payment never undoes it, whatever the tenant's switch says. */
    private fun reversals() =
        Source(
            record = RECEIPT_REVERSAL,
            from =
                RECEIPT_REVERSAL
                    .join(RECEIPT)
                    .on(RECEIPT.ORGANISATION_ID.eq(RECEIPT_REVERSAL.ORGANISATION_ID))
                    .and(RECEIPT.ID.eq(RECEIPT_REVERSAL.RECEIPT_ID)),
            waits = RECEIPT_REVERSAL.STATUS.eq(PENDING),
            requestedBy = RECEIPT_REVERSAL.PROPOSED_BY,
            requestedAt = RECEIPT_REVERSAL.PROPOSED_AT,
            neverBy = RECEIPT.CREATED_BY,
            label = RECEIPT.RECEIPT_NUMBER,
            parentId = RECEIPT.ID,
            memberId = RECEIPT.MEMBER_ID,
            employerId = RECEIPT.EMPLOYER_ID,
            branchId = RECEIPT.BRANCH_ID,
            amount = RECEIPT.AMOUNT,
            currency = RECEIPT.CURRENCY_CODE,
        )

    private fun resolutions() =
        Source(
            record = SUSPENSE_RESOLUTION,
            from =
                SUSPENSE_RESOLUTION
                    .join(SUSPENSE_ITEM)
                    .on(SUSPENSE_ITEM.ORGANISATION_ID.eq(SUSPENSE_RESOLUTION.ORGANISATION_ID))
                    .and(SUSPENSE_ITEM.ID.eq(SUSPENSE_RESOLUTION.SUSPENSE_ITEM_ID))
                    .join(RECEIPT)
                    .on(RECEIPT.ORGANISATION_ID.eq(SUSPENSE_ITEM.ORGANISATION_ID))
                    .and(RECEIPT.ID.eq(SUSPENSE_ITEM.RECEIPT_ID)),
            waits = SUSPENSE_RESOLUTION.STATUS.eq(PENDING),
            requestedBy = SUSPENSE_RESOLUTION.PROPOSED_BY,
            requestedAt = SUSPENSE_RESOLUTION.PROPOSED_AT,
            label = RECEIPT.RECEIPT_NUMBER,
            parentId = SUSPENSE_ITEM.ID,
            memberId = SUSPENSE_RESOLUTION.MEMBER_ID,
            employerId = SUSPENSE_RESOLUTION.EMPLOYER_ID,
            branchId = SUSPENSE_ITEM.BRANCH_ID,
            amount = SUSPENSE_ITEM.AMOUNT,
            currency = SUSPENSE_ITEM.CURRENCY_CODE,
        )

    /**
     * One to a bank or mobile-money account is approved with its batch, never alone, and cash that
     * its teller decides on waits for no approver (`PayoutApprovalService` refuses it).
     */
    private fun payouts() =
        Source(
            record = PAYOUT_INSTRUCTION,
            from = PAYOUT_INSTRUCTION,
            waits =
                PAYOUT_INSTRUCTION.STATUS
                    .eq(PENDING)
                    .and(
                        PAYOUT_INSTRUCTION.CHANNEL.`in`(
                            PayoutChannel.CASH.name,
                            PayoutChannel.CHEQUE.name,
                        ),
                    ).andNot(
                        PAYOUT_INSTRUCTION.CHANNEL
                            .eq(PayoutChannel.CASH.name)
                            .and(PAYOUT_INSTRUCTION.TELLER_DECIDES),
                    ),
            requestedBy = PAYOUT_INSTRUCTION.PROPOSED_BY,
            requestedAt = PAYOUT_INSTRUCTION.PROPOSED_AT,
            label = PAYOUT_INSTRUCTION.PAYOUT_NUMBER,
            memberId = PAYOUT_INSTRUCTION.MEMBER_ID,
            branchId = PAYOUT_INSTRUCTION.BRANCH_ID,
            amount = PAYOUT_INSTRUCTION.AMOUNT,
            currency = PAYOUT_INSTRUCTION.CURRENCY_CODE,
        )

    private fun batches() =
        Source(
            record = PAYOUT_BATCH,
            from =
                PAYOUT_BATCH
                    .join(SETTLEMENT_ACCOUNT)
                    .on(SETTLEMENT_ACCOUNT.ORGANISATION_ID.eq(PAYOUT_BATCH.ORGANISATION_ID))
                    .and(SETTLEMENT_ACCOUNT.ID.eq(PAYOUT_BATCH.SETTLEMENT_ACCOUNT_ID)),
            waits = PAYOUT_BATCH.STATUS.eq(PENDING),
            requestedBy = PAYOUT_BATCH.PROPOSED_BY,
            requestedAt = PAYOUT_BATCH.PROPOSED_AT,
            label = SETTLEMENT_ACCOUNT.NAME,
            amount = PAYOUT_BATCH.TOTAL_AMOUNT,
            currency = SETTLEMENT_ACCOUNT.CURRENCY_CODE,
        )

    private fun remittances() =
        Source(
            record = CHECKOFF_REMITTANCE,
            from =
                CHECKOFF_REMITTANCE
                    .join(CHECKOFF_CYCLE)
                    .on(CHECKOFF_CYCLE.ORGANISATION_ID.eq(CHECKOFF_REMITTANCE.ORGANISATION_ID))
                    .and(CHECKOFF_CYCLE.ID.eq(CHECKOFF_REMITTANCE.CHECKOFF_CYCLE_ID)),
            waits = CHECKOFF_REMITTANCE.STATUS.eq(PENDING),
            requestedBy = CHECKOFF_REMITTANCE.PROPOSED_BY,
            requestedAt = CHECKOFF_REMITTANCE.PROPOSED_AT,
            parentId = CHECKOFF_CYCLE.ID,
            employerId = CHECKOFF_CYCLE.EMPLOYER_ID,
            amount = CHECKOFF_REMITTANCE.UNPAID_AMOUNT,
            currency = CHECKOFF_CYCLE.CURRENCY_CODE,
        )

    /**
     * The branch is the member's, which the member module keeps. It answers for the few accounts
     * that wait, and the answer is read as one JSON object of member to branch.
     */
    private fun payoutAccounts(organisationId: UUID): Source {
        val waits = MEMBER_PAYOUT_ACCOUNT.STATUS.eq(PENDING)
        val members =
            dsl
                .selectDistinct(MEMBER_PAYOUT_ACCOUNT.MEMBER_ID)
                .from(MEMBER_PAYOUT_ACCOUNT)
                .where(MEMBER_PAYOUT_ACCOUNT.ORGANISATION_ID.eq(organisationId))
                .and(waits)
                .fetchSet { checkNotNull(it.value1()) }
        val branches =
            homeBranches
                .of(organisationId, members)
                .entries
                .joinToString(",", "{", "}") { (member, branch) -> "\"$member\":\"$branch\"" }
        return Source(
            record = MEMBER_PAYOUT_ACCOUNT,
            from = MEMBER_PAYOUT_ACCOUNT,
            waits = waits,
            requestedBy = MEMBER_PAYOUT_ACCOUNT.PROPOSED_BY,
            requestedAt = MEMBER_PAYOUT_ACCOUNT.PROPOSED_AT,
            memberId = MEMBER_PAYOUT_ACCOUNT.MEMBER_ID,
            branchId =
                DSL
                    .field(
                        "({0} ->> {1})",
                        SQLDataType.CLOB,
                        DSL.value(JSONB.valueOf(branches)),
                        MEMBER_PAYOUT_ACCOUNT.MEMBER_ID.cast(SQLDataType.CLOB),
                    ).cast(SQLDataType.UUID),
        )
    }

    private fun settlementAccounts() =
        Source(
            record = SETTLEMENT_ACCOUNT,
            from = SETTLEMENT_ACCOUNT,
            waits = SETTLEMENT_ACCOUNT.STATUS.eq(PENDING),
            requestedBy = SETTLEMENT_ACCOUNT.PROPOSED_BY,
            requestedAt = SETTLEMENT_ACCOUNT.PROPOSED_AT,
            label = SETTLEMENT_ACCOUNT.NAME,
            branchId = SETTLEMENT_ACCOUNT.BRANCH_ID,
        )

    private fun Record.toPending() =
        PendingPaymentApproval(
            type = PaymentApprovalType.valueOf(get(TYPE)),
            recordId = get(RECORD_ID),
            parentRecordId = get(PARENT_ID),
            label = get(LABEL),
            memberId = get(MEMBER_ID),
            employerId = get(EMPLOYER_ID),
            branchId = get(BRANCH_ID),
            amount = get(AMOUNT),
            currencyCode = get(CURRENCY),
            requestedBy = get(REQUESTED_BY),
            requestedAt = get(REQUESTED_AT).toInstant(),
        )

    /** Where one type's requests are, and which columns say what the list shows of them. */
    private data class Source(
        val record: Table<*>,
        val from: Table<*>,
        val waits: Condition,
        val requestedBy: Field<out UUID?>,
        val requestedAt: Field<OffsetDateTime?>,
        val neverBy: Field<UUID?>? = null,
        val label: Field<out String?> = DSL.inline(null, SQLDataType.VARCHAR),
        val parentId: Field<UUID?> = NO_ID,
        val memberId: Field<UUID?> = NO_ID,
        val employerId: Field<UUID?> = NO_ID,
        val branchId: Field<UUID?> = NO_ID,
        val amount: Field<BigDecimal?> = DSL.inline(null, SQLDataType.NUMERIC),
        val currency: Field<String?> = DSL.inline(null, SQLDataType.CHAR),
    )

    private companion object {
        const val PENDING = "PENDING"

        val FROM_TILL = TILL.`as`("from_till")
        val TO_TILL = TILL.`as`("to_till")
        val FROM_ACCOUNT = SETTLEMENT_ACCOUNT.`as`("from_account")
        val TO_ACCOUNT = SETTLEMENT_ACCOUNT.`as`("to_account")

        val NO_ID: Field<UUID?> = DSL.inline(null, SQLDataType.UUID)

        val TYPE: Field<String> = DSL.field(DSL.name("type"), String::class.java)
        val RECORD_ID: Field<UUID> = DSL.field(DSL.name("record_id"), UUID::class.java)
        val PARENT_ID: Field<UUID?> = DSL.field(DSL.name("parent_id"), SQLDataType.UUID)
        val LABEL: Field<String?> = DSL.field(DSL.name("label"), SQLDataType.CLOB)
        val MEMBER_ID: Field<UUID?> = DSL.field(DSL.name("member_id"), SQLDataType.UUID)
        val EMPLOYER_ID: Field<UUID?> = DSL.field(DSL.name("employer_id"), SQLDataType.UUID)
        val BRANCH_ID: Field<UUID?> = DSL.field(DSL.name("branch_id"), SQLDataType.UUID)
        val AMOUNT: Field<BigDecimal?> = DSL.field(DSL.name("amount"), SQLDataType.NUMERIC)
        val CURRENCY: Field<String?> = DSL.field(DSL.name("currency"), SQLDataType.CHAR)
        val REQUESTED_BY: Field<UUID?> = DSL.field(DSL.name("requested_by"), SQLDataType.UUID)
        val REQUESTED_AT: Field<OffsetDateTime> =
            DSL.field(DSL.name("requested_at"), OffsetDateTime::class.java)

        val COLUMNS =
            listOf(
                TYPE,
                RECORD_ID,
                PARENT_ID,
                LABEL,
                MEMBER_ID,
                EMPLOYER_ID,
                BRANCH_ID,
                AMOUNT,
                CURRENCY,
                REQUESTED_BY,
                REQUESTED_AT,
            )

        /** Two of the society's own names, as "Till 1 to Vault". */
        fun between(
            from: Field<String?>,
            to: Field<String?>,
        ): Field<String?> = from.concat(DSL.inline(" to ")).concat(to)
    }
}

/** The table's own column of that name. */
private fun Table<*>.uuid(name: String): Field<UUID?> =
    checkNotNull(field(name, UUID::class.java)) { "The table $this has no column $name." }

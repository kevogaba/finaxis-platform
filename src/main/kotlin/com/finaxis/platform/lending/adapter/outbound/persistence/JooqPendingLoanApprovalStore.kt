package com.finaxis.platform.lending.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.APPROVAL_POLICY
import com.finaxis.platform.jooq.tables.references.CORE_CAPITAL_FIGURE
import com.finaxis.platform.jooq.tables.references.LOAN_ACCOUNT
import com.finaxis.platform.jooq.tables.references.LOAN_ADJUSTMENT
import com.finaxis.platform.jooq.tables.references.LOAN_INSIDER
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import com.finaxis.platform.lending.application.approval.LoanApprovalFilter
import com.finaxis.platform.lending.application.approval.LoanApprovalType
import com.finaxis.platform.lending.application.approval.PendingLoanApproval
import com.finaxis.platform.lending.application.approval.PendingLoanApprovalStore
import com.finaxis.platform.lending.domain.DecisionStatus
import org.jooq.Condition
import org.jooq.DSLContext
import org.jooq.Field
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
 * Reads what waits for a decision in lending as one `UNION ALL`, a part for each type asked for.
 * Every part goes through [waiting], which holds the one rule of whose requests they are and where,
 * and the page and the counts read the same union, so they cannot disagree.
 */
@Component
class JooqPendingLoanApprovalStore(
    private val dsl: DSLContext,
) : PendingLoanApprovalStore {
    override fun page(
        filter: LoanApprovalFilter,
        page: Int,
        size: Int,
    ): List<PendingLoanApproval> =
        dsl
            .select(COLUMNS)
            .from(union(filter))
            .orderBy(REQUESTED_AT, TYPE, RECORD_ID)
            .limit(size)
            .offset(page.toLong() * size)
            .fetch { it.toPending() }

    override fun counts(filter: LoanApprovalFilter): Map<LoanApprovalType, Long> =
        dsl
            .select(TYPE, DSL.count())
            .from(union(filter))
            .groupBy(TYPE)
            .fetch()
            .associate { LoanApprovalType.valueOf(it.value1()) to it.value2().toLong() }

    private fun union(filter: LoanApprovalFilter): Table<Record> =
        filter.types.keys
            .map { waiting(it, sourceOf(it), filter) }
            .reduce { all, next -> all.unionAll(next) }
            .asTable("waiting")

    private fun sourceOf(type: LoanApprovalType): Source =
        when (type) {
            LoanApprovalType.WAIVER -> waivers()
            LoanApprovalType.PRODUCT_TERMS -> terms()
            LoanApprovalType.APPROVAL_POLICY -> policies()
            LoanApprovalType.INSIDER -> insiders()
            LoanApprovalType.INSIDER_END -> insiderEnds()
            LoanApprovalType.CORE_CAPITAL -> capital()
        }

    private fun waiting(
        type: LoanApprovalType,
        source: Source,
        filter: LoanApprovalFilter,
    ): Select<Record> {
        val requester = source.requestedBy
        val branches = filter.types.getValue(type)
        return dsl
            .select(
                listOf(
                    DSL.inline(type.name).`as`(TYPE),
                    source.recordId.`as`(RECORD_ID),
                    source.parentId.`as`(PARENT_ID),
                    source.label.cast(SQLDataType.CLOB).`as`(LABEL),
                    source.kind.cast(SQLDataType.CLOB).`as`(KIND),
                    source.memberId.`as`(MEMBER_ID),
                    source.branchId.`as`(BRANCH_ID),
                    source.amount.`as`(AMOUNT),
                    (
                        source.currency ?: DSL.`val`(
                            dsl.currencyOf(filter.organisationId),
                        )
                    ).`as`(CURRENCY),
                    requester.`as`(REQUESTED_BY),
                    source.requestedAt.`as`(REQUESTED_AT),
                ),
            ).from(source.from)
            .where(source.organisationId.eq(filter.organisationId))
            .and(source.waits)
            .and(
                if (filter.own) requester.eq(filter.actorId) else requester.ne(filter.actorId),
            ).and(branches?.let(source.branchId::`in`) ?: DSL.noCondition())
            .and(filter.branchId?.let(source.branchId::eq) ?: DSL.noCondition())
    }

    private fun waivers() =
        Source(
            organisationId = LOAN_ADJUSTMENT.ORGANISATION_ID,
            recordId = LOAN_ADJUSTMENT.ID,
            from =
                LOAN_ADJUSTMENT
                    .join(LOAN_ACCOUNT)
                    .on(LOAN_ACCOUNT.ORGANISATION_ID.eq(LOAN_ADJUSTMENT.ORGANISATION_ID))
                    .and(LOAN_ACCOUNT.ID.eq(LOAN_ADJUSTMENT.LOAN_ACCOUNT_ID)),
            waits = LOAN_ADJUSTMENT.STATUS.eq(PENDING),
            requestedBy = LOAN_ADJUSTMENT.PROPOSED_BY,
            requestedAt = LOAN_ADJUSTMENT.PROPOSED_AT,
            label = LOAN_ACCOUNT.LOAN_NUMBER,
            kind = LOAN_ADJUSTMENT.KIND,
            parentId = LOAN_ACCOUNT.ID,
            memberId = LOAN_ACCOUNT.MEMBER_ID,
            branchId = LOAN_ACCOUNT.BRANCH_ID,
            amount = LOAN_ADJUSTMENT.AMOUNT,
            currency = LOAN_ACCOUNT.CURRENCY_CODE,
        )

    private fun terms() =
        Source(
            organisationId = LOAN_PRODUCT_VERSION.ORGANISATION_ID,
            recordId = LOAN_PRODUCT_VERSION.ID,
            from =
                LOAN_PRODUCT_VERSION
                    .join(LOAN_PRODUCT)
                    .on(LOAN_PRODUCT.ORGANISATION_ID.eq(LOAN_PRODUCT_VERSION.ORGANISATION_ID))
                    .and(LOAN_PRODUCT.ID.eq(LOAN_PRODUCT_VERSION.LOAN_PRODUCT_ID)),
            waits = LOAN_PRODUCT_VERSION.STATUS.eq(PENDING),
            requestedBy = LOAN_PRODUCT_VERSION.PROPOSED_BY,
            requestedAt = LOAN_PRODUCT_VERSION.PROPOSED_AT,
            label = LOAN_PRODUCT.NAME,
            parentId = LOAN_PRODUCT.ID,
            currency = LOAN_PRODUCT.CURRENCY_CODE,
        )

    private fun policies() =
        Source(
            organisationId = APPROVAL_POLICY.ORGANISATION_ID,
            recordId = APPROVAL_POLICY.ID,
            from = APPROVAL_POLICY,
            waits = APPROVAL_POLICY.STATUS.eq(PENDING),
            requestedBy = APPROVAL_POLICY.PROPOSED_BY,
            requestedAt = APPROVAL_POLICY.PROPOSED_AT,
            label = APPROVAL_POLICY.NAME,
            parentId = APPROVAL_POLICY.ID,
        )

    private fun insiders() =
        Source(
            organisationId = LOAN_INSIDER.ORGANISATION_ID,
            recordId = LOAN_INSIDER.ID,
            from = LOAN_INSIDER,
            waits = LOAN_INSIDER.STATUS.eq(PENDING),
            requestedBy = LOAN_INSIDER.PROPOSED_BY,
            requestedAt = LOAN_INSIDER.PROPOSED_AT,
            kind = LOAN_INSIDER.CAPACITY,
            parentId = LOAN_INSIDER.ID,
            memberId = LOAN_INSIDER.MEMBER_ID,
        )

    private fun insiderEnds() =
        insiders().copy(
            waits =
                LOAN_INSIDER.STATUS
                    .eq(DecisionStatus.APPROVED.name)
                    .and(LOAN_INSIDER.END_PROPOSED_BY.isNotNull)
                    .and(LOAN_INSIDER.ENDED_BY.isNull),
            requestedBy = LOAN_INSIDER.END_PROPOSED_BY,
            requestedAt = LOAN_INSIDER.END_PROPOSED_AT,
        )

    private fun capital() =
        Source(
            organisationId = CORE_CAPITAL_FIGURE.ORGANISATION_ID,
            recordId = CORE_CAPITAL_FIGURE.ID,
            from = CORE_CAPITAL_FIGURE,
            waits = CORE_CAPITAL_FIGURE.STATUS.eq(PENDING),
            requestedBy = CORE_CAPITAL_FIGURE.PROPOSED_BY,
            requestedAt = CORE_CAPITAL_FIGURE.PROPOSED_AT,
            label = DSL.toChar(CORE_CAPITAL_FIGURE.AS_OF, "dd-mm-yyyy"),
            parentId = CORE_CAPITAL_FIGURE.ID,
            amount = CORE_CAPITAL_FIGURE.AMOUNT,
        )

    private fun Record.toPending() =
        PendingLoanApproval(
            type = LoanApprovalType.valueOf(get(TYPE)),
            recordId = get(RECORD_ID),
            parentRecordId = get(PARENT_ID),
            label = get(LABEL),
            kind = get(KIND),
            memberId = get(MEMBER_ID),
            branchId = get(BRANCH_ID),
            amount = get(AMOUNT),
            currencyCode = get(CURRENCY),
            requestedBy = get(REQUESTED_BY),
            requestedAt = get(REQUESTED_AT).toInstant(),
        )

    /** Where one type's requests are, and which columns say what the list shows of them. */
    private data class Source(
        val organisationId: Field<UUID?>,
        val recordId: Field<UUID?>,
        val from: Table<*>,
        val waits: Condition,
        val requestedBy: Field<UUID?>,
        val requestedAt: Field<OffsetDateTime?>,
        val parentId: Field<UUID?>,
        val label: Field<String?> = DSL.inline(null, SQLDataType.CLOB),
        val kind: Field<String?> = DSL.inline(null, SQLDataType.CLOB),
        val memberId: Field<UUID?> = NO_ID,
        val branchId: Field<UUID?> = NO_ID,
        val amount: Field<BigDecimal?> = DSL.inline(null, SQLDataType.NUMERIC),
        /** Null is the currency of the tenant. */
        val currency: Field<String?>? = null,
    )

    private companion object {
        const val PENDING = "PENDING"

        val NO_ID: Field<UUID?> = DSL.inline(null, SQLDataType.UUID)

        val TYPE: Field<String> = DSL.field(DSL.name("type"), String::class.java)
        val RECORD_ID: Field<UUID> = DSL.field(DSL.name("record_id"), UUID::class.java)
        val PARENT_ID: Field<UUID> = DSL.field(DSL.name("parent_id"), UUID::class.java)
        val LABEL: Field<String?> = DSL.field(DSL.name("label"), SQLDataType.CLOB)
        val KIND: Field<String?> = DSL.field(DSL.name("kind"), SQLDataType.CLOB)
        val MEMBER_ID: Field<UUID?> = DSL.field(DSL.name("member_id"), SQLDataType.UUID)
        val BRANCH_ID: Field<UUID?> = DSL.field(DSL.name("branch_id"), SQLDataType.UUID)
        val AMOUNT: Field<BigDecimal?> = DSL.field(DSL.name("amount"), SQLDataType.NUMERIC)
        val CURRENCY: Field<String> = DSL.field(DSL.name("currency"), String::class.java)
        val REQUESTED_BY: Field<UUID> = DSL.field(DSL.name("requested_by"), UUID::class.java)
        val REQUESTED_AT: Field<OffsetDateTime> =
            DSL.field(DSL.name("requested_at"), OffsetDateTime::class.java)

        val COLUMNS =
            listOf(
                TYPE,
                RECORD_ID,
                PARENT_ID,
                LABEL,
                KIND,
                MEMBER_ID,
                BRANCH_ID,
                AMOUNT,
                CURRENCY,
                REQUESTED_BY,
                REQUESTED_AT,
            )
    }
}

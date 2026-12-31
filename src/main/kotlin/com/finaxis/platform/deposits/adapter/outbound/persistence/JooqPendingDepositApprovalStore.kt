package com.finaxis.platform.deposits.adapter.outbound.persistence

import com.finaxis.platform.deposits.application.approval.DepositApprovalFilter
import com.finaxis.platform.deposits.application.approval.DepositApprovalType
import com.finaxis.platform.deposits.application.approval.PendingDepositApproval
import com.finaxis.platform.deposits.application.approval.PendingDepositApprovalStore
import com.finaxis.platform.deposits.domain.DepositFamily
import com.finaxis.platform.deposits.domain.FamilyPolicy
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT_REQUEST
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT_VERSION
import com.finaxis.platform.jooq.tables.references.REBATE_DECLARATION
import com.finaxis.platform.jooq.tables.references.UNCLAIMED_ASSET_CASE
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
 * Reads what waits for a decision in deposits as one `UNION ALL`, a part for each type asked for.
 * Every part goes through [waiting], which holds the one rule of whose requests they are and where,
 * and the page and the counts read the same union, so they cannot disagree.
 */
@Component
class JooqPendingDepositApprovalStore(
    private val dsl: DSLContext,
) : PendingDepositApprovalStore {
    override fun page(
        filter: DepositApprovalFilter,
        page: Int,
        size: Int,
    ): List<PendingDepositApproval> =
        dsl
            .select(COLUMNS)
            .from(union(filter))
            .orderBy(REQUESTED_AT, TYPE, RECORD_ID)
            .limit(size)
            .offset(page.toLong() * size)
            .fetch { it.toPending() }

    override fun counts(filter: DepositApprovalFilter): Map<DepositApprovalType, Long> =
        dsl
            .select(TYPE, DSL.count())
            .from(union(filter))
            .groupBy(TYPE)
            .fetch()
            .associate { DepositApprovalType.valueOf(it.value1()) to it.value2().toLong() }

    private fun union(filter: DepositApprovalFilter): Table<Record> =
        filter.types.keys
            .map { waiting(it, sourceOf(it), filter) }
            .reduce { all, next -> all.unionAll(next) }
            .asTable("waiting")

    private fun sourceOf(type: DepositApprovalType): Source =
        when (type) {
            DepositApprovalType.BOSA_ACCOUNT_REQUEST,
            DepositApprovalType.SAVINGS_ACCOUNT_REQUEST,
            -> accountRequests(familyOf { it.accountApprove == type.permission })

            DepositApprovalType.UNCLAIMED_SAVINGS -> unclaimed()

            DepositApprovalType.BOSA_INTEREST -> declarations()

            DepositApprovalType.BOSA_PRODUCT_TERMS,
            DepositApprovalType.SAVINGS_PRODUCT_TERMS,
            -> terms(familyOf { it.productApprove == type.permission })
        }

    private fun waiting(
        type: DepositApprovalType,
        source: Source,
        filter: DepositApprovalFilter,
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
                    source.currency.`as`(CURRENCY),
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

    private fun accountRequests(family: String) =
        Source(
            organisationId = DEPOSIT_ACCOUNT_REQUEST.ORGANISATION_ID,
            recordId = DEPOSIT_ACCOUNT_REQUEST.ID,
            from =
                DEPOSIT_ACCOUNT_REQUEST
                    .join(DEPOSIT_ACCOUNT)
                    .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT_REQUEST.ORGANISATION_ID))
                    .and(DEPOSIT_ACCOUNT.ID.eq(DEPOSIT_ACCOUNT_REQUEST.DEPOSIT_ACCOUNT_ID))
                    .join(DEPOSIT_PRODUCT)
                    .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                    .and(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID)),
            waits =
                DEPOSIT_ACCOUNT_REQUEST.STATUS
                    .eq(PENDING)
                    .and(DEPOSIT_ACCOUNT.DEPOSIT_FAMILY.eq(family)),
            requestedBy = DEPOSIT_ACCOUNT_REQUEST.REQUESTED_BY,
            requestedAt = DEPOSIT_ACCOUNT_REQUEST.REQUESTED_AT,
            label = DEPOSIT_ACCOUNT.ACCOUNT_NUMBER,
            kind = DEPOSIT_ACCOUNT_REQUEST.KIND,
            parentId = DEPOSIT_ACCOUNT.ID,
            memberId = DEPOSIT_ACCOUNT.MEMBER_ID,
            branchId = DEPOSIT_ACCOUNT.BRANCH_ID,
            amount = DEPOSIT_ACCOUNT_REQUEST.HOLD_AMOUNT,
        )

    /** What would leave is what the account holds, until the decision fixes it. */
    private fun unclaimed() =
        Source(
            organisationId = UNCLAIMED_ASSET_CASE.ORGANISATION_ID,
            recordId = UNCLAIMED_ASSET_CASE.ID,
            from =
                UNCLAIMED_ASSET_CASE
                    .join(DEPOSIT_ACCOUNT)
                    .on(DEPOSIT_ACCOUNT.ORGANISATION_ID.eq(UNCLAIMED_ASSET_CASE.ORGANISATION_ID))
                    .and(DEPOSIT_ACCOUNT.ID.eq(UNCLAIMED_ASSET_CASE.DEPOSIT_ACCOUNT_ID))
                    .join(DEPOSIT_BALANCE)
                    .on(DEPOSIT_BALANCE.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                    .and(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID.eq(DEPOSIT_ACCOUNT.ID))
                    .join(DEPOSIT_PRODUCT)
                    .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(DEPOSIT_ACCOUNT.ORGANISATION_ID))
                    .and(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_ACCOUNT.DEPOSIT_PRODUCT_ID)),
            waits = UNCLAIMED_ASSET_CASE.STATUS.eq(PENDING),
            requestedBy = UNCLAIMED_ASSET_CASE.PROPOSED_BY,
            requestedAt = UNCLAIMED_ASSET_CASE.PROPOSED_AT,
            label = DEPOSIT_ACCOUNT.ACCOUNT_NUMBER,
            parentId = DEPOSIT_ACCOUNT.ID,
            memberId = DEPOSIT_ACCOUNT.MEMBER_ID,
            branchId = DEPOSIT_ACCOUNT.BRANCH_ID,
            amount = DEPOSIT_BALANCE.LEDGER_BALANCE,
        )

    private fun declarations() =
        Source(
            organisationId = REBATE_DECLARATION.ORGANISATION_ID,
            recordId = REBATE_DECLARATION.ID,
            from =
                REBATE_DECLARATION
                    .join(DEPOSIT_PRODUCT)
                    .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(REBATE_DECLARATION.ORGANISATION_ID))
                    .and(DEPOSIT_PRODUCT.ID.eq(REBATE_DECLARATION.DEPOSIT_PRODUCT_ID)),
            waits = REBATE_DECLARATION.STATUS.eq(PENDING),
            requestedBy = REBATE_DECLARATION.DECLARED_BY,
            requestedAt = REBATE_DECLARATION.DECLARED_AT,
            label = DEPOSIT_PRODUCT.NAME,
            kind = REBATE_DECLARATION.KIND,
            parentId = DEPOSIT_PRODUCT.ID,
            amount = REBATE_DECLARATION.TOTAL_GROSS,
        )

    private fun terms(family: String) =
        Source(
            organisationId = DEPOSIT_PRODUCT_VERSION.ORGANISATION_ID,
            recordId = DEPOSIT_PRODUCT_VERSION.ID,
            from =
                DEPOSIT_PRODUCT_VERSION
                    .join(DEPOSIT_PRODUCT)
                    .on(DEPOSIT_PRODUCT.ORGANISATION_ID.eq(DEPOSIT_PRODUCT_VERSION.ORGANISATION_ID))
                    .and(DEPOSIT_PRODUCT.ID.eq(DEPOSIT_PRODUCT_VERSION.DEPOSIT_PRODUCT_ID)),
            waits =
                DEPOSIT_PRODUCT_VERSION.STATUS
                    .eq(PENDING)
                    .and(DEPOSIT_PRODUCT.DEPOSIT_FAMILY.eq(family)),
            requestedBy = DEPOSIT_PRODUCT_VERSION.PROPOSED_BY,
            requestedAt = DEPOSIT_PRODUCT_VERSION.PROPOSED_AT,
            label = DEPOSIT_PRODUCT.NAME,
            parentId = DEPOSIT_PRODUCT.ID,
        )

    private fun familyOf(decides: (FamilyPolicy) -> Boolean): String =
        DepositFamily.entries
            .map(FamilyPolicy::of)
            .single(decides)
            .family.name

    private fun Record.toPending() =
        PendingDepositApproval(
            type = DepositApprovalType.valueOf(get(TYPE)),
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
        val label: Field<String?>,
        val parentId: Field<UUID?>,
        val kind: Field<String?> = DSL.inline(null, SQLDataType.CLOB),
        val memberId: Field<UUID?> = NO_ID,
        val branchId: Field<UUID?> = NO_ID,
        val amount: Field<BigDecimal?> = DSL.inline(null, SQLDataType.NUMERIC),
        val currency: Field<String?> = DEPOSIT_PRODUCT.CURRENCY_CODE,
    )

    private companion object {
        const val PENDING = "PENDING"

        val NO_ID: Field<UUID?> = DSL.inline(null, SQLDataType.UUID)

        val TYPE: Field<String> = DSL.field(DSL.name("type"), String::class.java)
        val RECORD_ID: Field<UUID> = DSL.field(DSL.name("record_id"), UUID::class.java)
        val PARENT_ID: Field<UUID> = DSL.field(DSL.name("parent_id"), UUID::class.java)
        val LABEL: Field<String> = DSL.field(DSL.name("label"), String::class.java)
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

package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.jooq.tables.references.RECEIPT
import com.finaxis.platform.jooq.tables.references.SUSPENSE_ITEM
import org.jooq.Condition
import org.jooq.Field
import org.jooq.OrderField
import org.jooq.impl.DSL
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Whom a row of `RECEIPT` names, and named (#577). Money taken back from a member waits in
 * suspense, where its item keeps who that was, and may then be given to somebody else.
 */
internal object ReceiptNaming {
    /** The receipt names [memberId], or did. */
    fun everNamed(memberId: UUID): Condition =
        RECEIPT.MEMBER_ID.eq(memberId).or(
            DSL.exists(
                DSL
                    .selectOne()
                    .from(SUSPENSE_ITEM)
                    .where(takenBack())
                    .and(SUSPENSE_ITEM.FORMER_MEMBER_ID.eq(memberId)),
            ),
        )

    /** Whom the receipt named at [moment]: the first it was taken from since, or its member. */
    fun namedAt(moment: Field<OffsetDateTime?>): Field<UUID?> =
        DSL.coalesce(
            former(SUSPENSE_ITEM.CREATED_AT.ge(moment), SUSPENSE_ITEM.CREATED_AT.asc()),
            RECEIPT.MEMBER_ID,
        )

    /** Whom the receipt names, or named last while it names nobody. */
    fun lastNamed(): Field<UUID?> =
        DSL.coalesce(
            RECEIPT.MEMBER_ID,
            former(DSL.noCondition(), SUSPENSE_ITEM.CREATED_AT.desc()),
        )

    private fun former(
        within: Condition,
        order: OrderField<*>,
    ): Field<UUID?> =
        DSL.field(
            DSL
                .select(SUSPENSE_ITEM.FORMER_MEMBER_ID)
                .from(SUSPENSE_ITEM)
                .where(takenBack())
                .and(within)
                .orderBy(order)
                .limit(DSL.inline(1)),
        )

    private fun takenBack(): Condition =
        SUSPENSE_ITEM.ORGANISATION_ID
            .eq(RECEIPT.ORGANISATION_ID)
            .and(SUSPENSE_ITEM.RECEIPT_ID.eq(RECEIPT.ID))
            .and(SUSPENSE_ITEM.FORMER_MEMBER_ID.isNotNull)
}

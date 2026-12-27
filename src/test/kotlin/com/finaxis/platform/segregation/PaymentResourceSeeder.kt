package com.finaxis.platform.segregation

import com.finaxis.platform.accounting.domain.AccountMapping
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.jooq.tables.references.FILE_PROFILE
import com.finaxis.platform.jooq.tables.references.SETTLEMENT_ACCOUNT
import org.jooq.DSLContext
import org.jooq.JSONB
import java.time.OffsetDateTime
import java.util.UUID

/**
 * What the approved mapping set of [organisation] maps: [cash], and a settlement account no other
 * row stands on, so that a probe may propose one with its own ids.
 */
internal fun approvedMappings(
    schema: JournalSchemaFixture,
    organisation: UUID,
    cash: UUID,
): List<AccountMapping> =
    listOf(
        AccountMapping(AccountRole.CASH, cash),
        AccountMapping(
            AccountRole.SETTLEMENT,
            schema.insertAccount(organisation, "1090", "ASSET"),
        ),
    )

/** Plants a tenant's file profiles and an APPROVED settlement account that uses one (#568). */
internal class PaymentResourceSeeder(
    private val dsl: DSLContext,
) {
    /** The profile and account of [organisation], over what is already [seeded]. */
    fun seed(
        organisation: UUID,
        admin: UUID,
        marker: String,
        seeded: Map<ResourceKind, UUID>,
    ): Map<ResourceKind, UUID> {
        val profile = profile(organisation, admin, marker, "SEG", STATEMENT)
        val payout = profile(organisation, admin, marker, "SEG_PAYOUT", PAYOUT)
        return mapOf(
            ResourceKind.FILE_PROFILE to profile,
            ResourceKind.PAYOUT_FILE_PROFILE to payout,
            ResourceKind.SETTLEMENT_ACCOUNT to
                account(organisation, admin, marker, seeded, profile),
        )
    }

    private fun profile(
        organisation: UUID,
        admin: UUID,
        marker: String,
        code: String,
        file: SeededFile,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(FILE_PROFILE)
            .set(FILE_PROFILE.ORGANISATION_ID, organisation)
            .set(FILE_PROFILE.CODE, code)
            .set(FILE_PROFILE.NAME, marker)
            .set(FILE_PROFILE.KIND, file.kind)
            .set(FILE_PROFILE.FORMAT, file.format)
            .set(FILE_PROFILE.DEFINITION, JSONB.jsonb(file.definition))
            .set(FILE_PROFILE.STATUS, "ACTIVE")
            .set(FILE_PROFILE.CREATED_AT, now)
            .set(FILE_PROFILE.CREATED_BY, admin)
            .set(FILE_PROFILE.UPDATED_AT, now)
            .set(FILE_PROFILE.UPDATED_BY, admin)
            .returning(FILE_PROFILE.ID)
            .fetchSingle()
            .id!!
    }

    private fun account(
        organisation: UUID,
        admin: UUID,
        marker: String,
        seeded: Map<ResourceKind, UUID>,
        profile: UUID,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(SETTLEMENT_ACCOUNT)
            .set(SETTLEMENT_ACCOUNT.ORGANISATION_ID, organisation)
            .set(SETTLEMENT_ACCOUNT.CODE, "SEG")
            .set(SETTLEMENT_ACCOUNT.NAME, marker)
            .set(SETTLEMENT_ACCOUNT.KIND, "BANK")
            .set(SETTLEMENT_ACCOUNT.BRANCH_ID, seeded.getValue(ResourceKind.BRANCH))
            .set(SETTLEMENT_ACCOUNT.CURRENCY_CODE, "KES")
            .set(
                SETTLEMENT_ACCOUNT.MAPPING_SET_ID,
                seeded.getValue(ResourceKind.APPROVED_ACCOUNT_MAPPING_SET),
            ).set(SETTLEMENT_ACCOUNT.GL_ACCOUNT_ID, seeded.getValue(ResourceKind.GL_ACCOUNT))
            .set(SETTLEMENT_ACCOUNT.STATEMENT_PROFILE_ID, profile)
            .set(SETTLEMENT_ACCOUNT.STATEMENT_EXPECTED, false)
            .set(SETTLEMENT_ACCOUNT.STATUS, "APPROVED")
            .set(SETTLEMENT_ACCOUNT.DECIDED_BY, admin)
            .set(SETTLEMENT_ACCOUNT.DECIDED_AT, now)
            .set(SETTLEMENT_ACCOUNT.SELF_APPROVED, true)
            .set(SETTLEMENT_ACCOUNT.PROPOSED_BY, admin)
            .set(SETTLEMENT_ACCOUNT.PROPOSED_AT, now)
            .set(SETTLEMENT_ACCOUNT.CREATED_AT, now)
            .set(SETTLEMENT_ACCOUNT.CREATED_BY, admin)
            .set(SETTLEMENT_ACCOUNT.UPDATED_AT, now)
            .set(SETTLEMENT_ACCOUNT.UPDATED_BY, admin)
            .returning(SETTLEMENT_ACCOUNT.ID)
            .fetchSingle()
            .id!!
    }

    /** What tells one seeded layout from the other. */
    private data class SeededFile(
        val kind: String,
        val format: String,
        val definition: String,
    )

    private companion object {
        val STATEMENT = SeededFile("STATEMENT", "MT940", "{}")
        val PAYOUT = SeededFile("PAYOUT_BATCH", "CSV", """{"columns": []}""")
    }
}

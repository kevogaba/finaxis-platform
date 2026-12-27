package com.finaxis.platform.segregation

import com.finaxis.platform.accounting.domain.AccountMapping
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.jooq.tables.references.CASH_TRANSFER
import com.finaxis.platform.jooq.tables.references.FILE_PROFILE
import com.finaxis.platform.jooq.tables.references.SETTLEMENT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.TELLER_APPROVAL
import com.finaxis.platform.jooq.tables.references.TILL
import com.finaxis.platform.jooq.tables.references.TILL_MOVEMENT
import com.finaxis.platform.jooq.tables.references.TILL_SESSION
import com.finaxis.platform.payments.application.payout.MemberPayoutAccountService
import org.jooq.DSLContext
import org.jooq.Field
import org.jooq.JSONB
import java.math.BigDecimal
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

/**
 * Plants a tenant's file profiles and an APPROVED settlement account that uses one (#568), and its
 * cash (#570), what it pays its members (#572), what they paid it (#573), what nobody
 * recognises (#577) and what their employer is asked for (#575).
 */
internal class PaymentResourceSeeder(
    private val dsl: DSLContext,
    private val payoutAccounts: MemberPayoutAccountService,
    private val files: SeededFiles,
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
        val schedule = profile(organisation, admin, marker, "SEG_CHECKOFF", CHECKOFF)
        val statements = StatementResourceSeeder(dsl)
        val account =
            account(
                organisation,
                admin,
                marker,
                seeded +
                    mapOf(
                        ResourceKind.FILE_PROFILE to profile,
                        ResourceKind.PAYOUT_FILE_PROFILE to payout,
                    ),
            )
        val paid =
            seeded +
                mapOf(
                    ResourceKind.PAYOUT_FILE_PROFILE to payout,
                    ResourceKind.CHECKOFF_FILE_PROFILE to schedule,
                    ResourceKind.SETTLEMENT_ACCOUNT to account,
                )
        val payouts =
            PayoutResourceSeeder(dsl, payoutAccounts, files)
                .seed(organisation, admin, marker, paid)
        val cash = cash(organisation, admin, marker, seeded, account)
        val statement = statements.seed(organisation, account, profile, marker)
        val exception =
            statements.exception(
                organisation,
                account,
                statement.getValue(ResourceKind.STATEMENT_LINE),
            )
        return mapOf(
            ResourceKind.FILE_PROFILE to profile,
            ResourceKind.PAYOUT_FILE_PROFILE to payout,
            ResourceKind.CHECKOFF_FILE_PROFILE to schedule,
            ResourceKind.SETTLEMENT_ACCOUNT to account,
            ResourceKind.RECONCILIATION_EXCEPTION to exception,
            ResourceKind.DAY_END_CARRY_FORWARD to
                statements.carryForward(organisation, admin, exception, marker),
        ) + statement +
            payouts +
            ReceiptResourceSeeder(dsl).seed(organisation, admin, marker, paid) +
            SuspenseResourceSeeder(dsl).seed(organisation, admin, marker, paid) +
            cash +
            mapOf(
                ResourceKind.TELLER_APPROVAL to
                    tellerApproval(organisation, admin, seeded + payouts + cash),
            ) +
            CheckoffResourceSeeder(dsl).seed(
                organisation,
                admin,
                marker,
                paid,
                files.store(organisation, admin, "$marker schedule"),
            )
    }

    /** A till in the administrator's hands, the vault, and cash asked for between them. */
    private fun cash(
        organisation: UUID,
        admin: UUID,
        marker: String,
        seeded: Map<ResourceKind, UUID>,
        account: UUID,
    ): Map<ResourceKind, UUID> {
        val branch = seeded.getValue(ResourceKind.BRANCH)
        val till = till(organisation, branch, "TILL", marker)
        val vault = till(organisation, branch, "VAULT", marker)
        val now = OffsetDateTime.now()
        val session =
            dsl
                .insertInto(TILL_SESSION)
                .set(TILL_SESSION.ORGANISATION_ID, organisation)
                .set(TILL_SESSION.TILL_ID, till)
                .set(TILL_SESSION.TELLER_USER_ID, admin)
                .set(TILL_SESSION.BUSINESS_DATE, now.toLocalDate())
                .set(TILL_SESSION.STATUS, "OPEN")
                .set(TILL_SESSION.OPENING_BALANCE, BigDecimal.ZERO)
                .set(TILL_SESSION.CREATED_AT, now)
                .set(TILL_SESSION.CREATED_BY, admin)
                .set(TILL_SESSION.UPDATED_AT, now)
                .returning(TILL_SESSION.ID)
                .fetchSingle()
                .id!!
        dsl
            .insertInto(TILL_MOVEMENT)
            .set(TILL_MOVEMENT.ORGANISATION_ID, organisation)
            .set(TILL_MOVEMENT.TILL_ID, till)
            .set(TILL_MOVEMENT.TILL_SESSION_ID, session)
            .set(TILL_MOVEMENT.MOVEMENT_TYPE, "TRANSFER_IN")
            .set(TILL_MOVEMENT.AMOUNT, BigDecimal.TEN)
            .set(TILL_MOVEMENT.BUSINESS_DATE, now.toLocalDate())
            .set(TILL_MOVEMENT.SOURCE_REFERENCE, "Segregation $marker")
            .set(TILL_MOVEMENT.JOURNAL_ENTRY_ID, seeded.getValue(ResourceKind.JOURNAL))
            .set(TILL_MOVEMENT.CREATED_AT, now)
            .execute()
        return mapOf(
            ResourceKind.TILL to till,
            ResourceKind.VAULT to vault,
            ResourceKind.TILL_SESSION to session,
            ResourceKind.CASH_TRANSFER to
                transfer(
                    organisation,
                    admin,
                    marker,
                    till,
                    mapOf(CASH_TRANSFER.TO_TILL_ID to vault),
                ),
            ResourceKind.TREASURY_TRANSFER to
                transfer(
                    organisation,
                    admin,
                    marker,
                    vault,
                    mapOf(
                        CASH_TRANSFER.TO_SETTLEMENT_ACCOUNT_ID to account,
                        CASH_TRANSFER.EXPECTED_ON to now.toLocalDate(),
                    ),
                ),
        )
    }

    /** The payout, which its teller asks to pay at the open session. */
    private fun tellerApproval(
        organisation: UUID,
        admin: UUID,
        seeded: Map<ResourceKind, UUID>,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(TELLER_APPROVAL)
            .set(TELLER_APPROVAL.ORGANISATION_ID, organisation)
            .set(TELLER_APPROVAL.TILL_SESSION_ID, seeded.getValue(ResourceKind.TILL_SESSION))
            .set(TELLER_APPROVAL.OPERATION, "PAYOUT")
            .set(TELLER_APPROVAL.MEMBER_ID, seeded.getValue(ResourceKind.CHANGED_MEMBER))
            .set(TELLER_APPROVAL.PAYOUT_INSTRUCTION_ID, seeded.getValue(ResourceKind.PAYOUT))
            .set(TELLER_APPROVAL.AMOUNT, BigDecimal.TEN)
            .set(TELLER_APPROVAL.CURRENCY_CODE, "KES")
            .set(TELLER_APPROVAL.STATUS, "PENDING")
            .set(TELLER_APPROVAL.PROPOSED_BY, admin)
            .set(TELLER_APPROVAL.PROPOSED_AT, now)
            .set(TELLER_APPROVAL.CREATED_AT, now)
            .set(TELLER_APPROVAL.UPDATED_AT, now)
            .returning(TELLER_APPROVAL.ID)
            .fetchSingle()
            .id!!
    }

    private fun transfer(
        organisation: UUID,
        admin: UUID,
        marker: String,
        from: UUID,
        to: Map<out Field<*>, Any>,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(CASH_TRANSFER)
            .set(CASH_TRANSFER.ORGANISATION_ID, organisation)
            .set(CASH_TRANSFER.FROM_TILL_ID, from)
            .set(to)
            .set(CASH_TRANSFER.AMOUNT, BigDecimal.TEN)
            .set(CASH_TRANSFER.REQUEST_REASON, "Segregation $marker")
            .set(CASH_TRANSFER.STATUS, "PENDING")
            .set(CASH_TRANSFER.PROPOSED_BY, admin)
            .set(CASH_TRANSFER.PROPOSED_AT, now)
            .set(CASH_TRANSFER.CREATED_AT, now)
            .set(CASH_TRANSFER.UPDATED_AT, now)
            .returning(CASH_TRANSFER.ID)
            .fetchSingle()
            .id!!
    }

    private fun till(
        organisation: UUID,
        branch: UUID,
        kind: String,
        marker: String,
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(TILL)
            .set(TILL.ORGANISATION_ID, organisation)
            .set(TILL.BRANCH_ID, branch)
            .set(TILL.CODE, "SEG_$kind")
            .set(TILL.NAME, marker)
            .set(TILL.KIND, kind)
            .set(TILL.CURRENCY_CODE, "KES")
            .set(TILL.CASH_LIMIT, BigDecimal(1000))
            .set(TILL.CASH_BALANCE, BigDecimal.TEN)
            .set(TILL.STATUS, "ACTIVE")
            .set(TILL.CREATED_AT, now)
            .set(TILL.UPDATED_AT, now)
            .returning(TILL.ID)
            .fetchSingle()
            .id!!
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
            .set(
                SETTLEMENT_ACCOUNT.STATEMENT_PROFILE_ID,
                seeded.getValue(ResourceKind.FILE_PROFILE),
            ).set(
                SETTLEMENT_ACCOUNT.PAYOUT_PROFILE_ID,
                seeded.getValue(ResourceKind.PAYOUT_FILE_PROFILE),
            ).set(SETTLEMENT_ACCOUNT.STATEMENT_EXPECTED, false)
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
        val CHECKOFF = SeededFile("CHECKOFF_SCHEDULE", "CSV", """{"columns": []}""")
    }
}

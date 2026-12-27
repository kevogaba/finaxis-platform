package com.finaxis.platform.payments

import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.approvedMappingSet
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.roleLeg
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.jooq.tables.references.FILE_PROFILE
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.ORGANISATION_SETTING
import com.finaxis.platform.jooq.tables.references.SETTLEMENT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.STATEMENT_IMPORT
import com.finaxis.platform.jooq.tables.references.STATEMENT_LINE
import com.finaxis.platform.jooq.tables.references.STORED_OBJECT
import com.finaxis.platform.payments.TillFixture.Society
import org.jooq.DSLContext
import org.jooq.JSONB
import org.jooq.impl.DSL
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/**
 * A society that moves money between its vault, its bank and its float (#576): what [TillFixture]
 * gives, with both accounts, one account for money on its way, and the four rules.
 */
internal class TreasuryFixture(
    private val context: ApplicationContext,
    private val dsl: DSLContext,
) {
    /** The society behind it. */
    val tills = TillFixture(context, dsl)
    private val schema = JournalSchemaFixture(dsl)

    /** The society, its accounts and the ledger account behind each. */
    data class Treasury(
        val society: Society,
        val bank: UUID,
        val bankLedger: UUID,
        val float: UUID,
        val floatLedger: UUID,
        val transit: UUID,
    ) {
        /** The tenant and its two people. */
        val tenant get() = society.tenant
    }

    /** A new society, whose maker holds a vault of 5000. */
    fun treasury(): Treasury {
        val society = tills.society()
        val tenant = society.tenant
        listOf(tenant.maker, tenant.checker).forEach {
            tills.payments.grant(tenant, it, "journal.reverse", "journal.post_inter_branch")
        }
        val transit = schema.insertAccount(tenant.id, "1950", "ASSET")
        val own =
            mapOf(
                AccountRole.CASH to society.cash,
                AccountRole.CASH_OVER_SHORT to society.difference,
                AccountRole.TRANSIT to transit,
            )
        tills.payments.store(tenant, "payments_mapping_set_id", set(society, own).toString())
        val floatLedger = schema.insertAccount(tenant.id, "1020", "ASSET")
        val treasury =
            Treasury(
                society = society,
                bank = account(society, "BANK_1", "BANK", tenant.glAccount, transit),
                bankLedger = tenant.glAccount,
                float = account(society, "FLOAT_1", "MOBILE_MONEY_FLOAT", floatLedger, transit),
                floatLedger = floatLedger,
                transit = transit,
            )
        approveRules(society)
        tills.stock(society.vault, "5000")
        tills.open(society, society.vault, tenant.maker)
        return treasury
    }

    /** Has the vaults keep money on its way in [transit] from now on. */
    fun remap(
        treasury: Treasury,
        transit: UUID,
    ) {
        val society = treasury.society
        val roles =
            mapOf(
                AccountRole.CASH to society.cash,
                AccountRole.CASH_OVER_SHORT to society.difference,
                AccountRole.TRANSIT to transit,
            )
        dsl
            .update(ORGANISATION_SETTING)
            .set(ORGANISATION_SETTING.SETTING_VALUE, JSONB.valueOf("\"${set(society, roles)}\""))
            .where(ORGANISATION_SETTING.ORGANISATION_ID.eq(society.tenant.id))
            .and(ORGANISATION_SETTING.SETTING_KEY.eq("payments_mapping_set_id"))
            .execute()
    }

    /** An approved settlement account [code] of [society], on [ledger]. */
    fun account(
        society: Society,
        code: String,
        kind: String,
        ledger: UUID,
        transit: UUID?,
    ): UUID {
        val now = OffsetDateTime.now()
        val tenant = society.tenant
        val roles =
            listOfNotNull(
                AccountRole.SETTLEMENT to ledger,
                transit?.let { AccountRole.TRANSIT to it },
            ).toMap()
        return dsl
            .insertInto(SETTLEMENT_ACCOUNT)
            .set(SETTLEMENT_ACCOUNT.ORGANISATION_ID, tenant.id)
            .set(SETTLEMENT_ACCOUNT.CODE, code)
            .set(SETTLEMENT_ACCOUNT.NAME, code)
            .set(SETTLEMENT_ACCOUNT.KIND, kind)
            .set(SETTLEMENT_ACCOUNT.BRANCH_ID, tenant.branch)
            .set(SETTLEMENT_ACCOUNT.CURRENCY_CODE, "KES")
            .set(SETTLEMENT_ACCOUNT.MAPPING_SET_ID, set(society, roles))
            .set(SETTLEMENT_ACCOUNT.GL_ACCOUNT_ID, ledger)
            .set(SETTLEMENT_ACCOUNT.FLOAT_MINIMUM, BigDecimal("100"))
            .set(SETTLEMENT_ACCOUNT.FLOAT_MAXIMUM, BigDecimal("500"))
            .set(SETTLEMENT_ACCOUNT.STATEMENT_EXPECTED, false)
            .set(SETTLEMENT_ACCOUNT.STATUS, "APPROVED")
            .set(SETTLEMENT_ACCOUNT.PROPOSED_BY, tenant.maker)
            .set(SETTLEMENT_ACCOUNT.PROPOSED_AT, now)
            .set(SETTLEMENT_ACCOUNT.DECIDED_BY, tenant.checker)
            .set(SETTLEMENT_ACCOUNT.DECIDED_AT, now)
            .set(SETTLEMENT_ACCOUNT.CREATED_AT, now)
            .set(SETTLEMENT_ACCOUNT.UPDATED_AT, now)
            .returning(SETTLEMENT_ACCOUNT.ID)
            .fetchSingle()
            .id!!
    }

    /** A line of the statement of [account] that shows [amount] going [direction]. */
    fun line(
        treasury: Treasury,
        account: UUID,
        amount: String,
        direction: String = "IN",
    ): UUID {
        val now = OffsetDateTime.now()
        val today = treasury.society.today
        val number = dsl.fetchCount(STATEMENT_LINE) + 1
        val import = import(treasury, account, number)
        return dsl
            .insertInto(STATEMENT_LINE)
            .set(STATEMENT_LINE.ORGANISATION_ID, treasury.tenant.id)
            .set(STATEMENT_LINE.SETTLEMENT_ACCOUNT_ID, account)
            .set(STATEMENT_LINE.STATEMENT_IMPORT_ID, import)
            .set(STATEMENT_LINE.LINE_NUMBER, 1)
            .set(STATEMENT_LINE.BOOKED_ON, today)
            .set(STATEMENT_LINE.VALUE_DATE, today)
            .set(STATEMENT_LINE.DIRECTION, direction)
            .set(STATEMENT_LINE.AMOUNT, BigDecimal(amount))
            .set(STATEMENT_LINE.REFERENCE, "LINE-$number")
            .set(STATEMENT_LINE.OCCURRENCE, 1)
            .set(STATEMENT_LINE.MATCH_STATUS, "UNMATCHED")
            .set(STATEMENT_LINE.CREATED_AT, now)
            .returning(STATEMENT_LINE.ID)
            .fetchSingle()
            .id!!
    }

    /** The import of [number] that a line of [account] came with. */
    private fun import(
        treasury: Treasury,
        account: UUID,
        number: Int,
    ): UUID {
        val now = OffsetDateTime.now()
        val tenant = treasury.tenant.id
        val file = uuidV7()
        dsl
            .insertInto(STORED_OBJECT)
            .set(STORED_OBJECT.ID, file)
            .set(STORED_OBJECT.ORGANISATION_ID, tenant)
            .set(STORED_OBJECT.STORAGE_KEY, file.toString())
            .set(STORED_OBJECT.CONTENT_TYPE, "application/octet-stream")
            .set(STORED_OBJECT.SIZE_BYTES, 1L)
            .set(STORED_OBJECT.SHA256, ByteArray(DIGEST_BYTES))
            .set(STORED_OBJECT.OBJECT_KEY_ENC, "not-read")
            .set(STORED_OBJECT.ENCRYPTION_FORMAT, "AES-256-GCM.v1")
            .set(STORED_OBJECT.STATUS, "STORED")
            .set(STORED_OBJECT.CREATED_AT, now)
            .set(STORED_OBJECT.UPDATED_AT, now)
            .execute()
        val profile =
            dsl
                .insertInto(FILE_PROFILE)
                .set(FILE_PROFILE.ORGANISATION_ID, tenant)
                .set(FILE_PROFILE.CODE, "LAYOUT_$number")
                .set(FILE_PROFILE.NAME, "Layout")
                .set(FILE_PROFILE.KIND, "STATEMENT")
                .set(FILE_PROFILE.FORMAT, "MT940")
                .set(FILE_PROFILE.DEFINITION, JSONB.jsonb("{}"))
                .set(FILE_PROFILE.STATUS, "ACTIVE")
                .set(FILE_PROFILE.CREATED_AT, now)
                .set(FILE_PROFILE.UPDATED_AT, now)
                .returning(FILE_PROFILE.ID)
                .fetchSingle()
                .id!!
        return dsl
            .insertInto(STATEMENT_IMPORT)
            .set(STATEMENT_IMPORT.ORGANISATION_ID, tenant)
            .set(STATEMENT_IMPORT.SETTLEMENT_ACCOUNT_ID, account)
            .set(STATEMENT_IMPORT.FILE_PROFILE_ID, profile)
            .set(STATEMENT_IMPORT.STORED_OBJECT_ID, file)
            .set(STATEMENT_IMPORT.CONTENT_DIGEST, ByteArray(DIGEST_BYTES) { number.toByte() })
            .set(STATEMENT_IMPORT.PERIOD_FROM, treasury.society.today)
            .set(STATEMENT_IMPORT.PERIOD_TO, treasury.society.today)
            .set(STATEMENT_IMPORT.STATUS, "PARSED")
            .set(STATEMENT_IMPORT.LINE_COUNT, 1)
            .set(STATEMENT_IMPORT.NEW_LINE_COUNT, 1)
            .set(STATEMENT_IMPORT.CREATED_AT, now)
            .set(STATEMENT_IMPORT.UPDATED_AT, now)
            .returning(STATEMENT_IMPORT.ID)
            .fetchSingle()
            .id!!
    }

    /** Posts a journal into the account of money on its way that no transfer made. */
    fun stray(treasury: Treasury): UUID =
        schema.insertBalancedJournal(
            JournalSchemaFixture.Tenant(
                organisationId = treasury.tenant.id,
                branchId = treasury.tenant.branch,
                fiscalPeriodId =
                    dsl
                        .fetchSingle(
                            ACCOUNTING_FISCAL_PERIOD,
                            ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID.eq(treasury.tenant.id),
                        ).id!!,
                debitAccountId = treasury.transit,
                creditAccountId = treasury.bankLedger,
            ),
        )

    /** The debits less the credits of [account] in the whole ledger. */
    fun balance(
        treasury: Treasury,
        account: UUID,
    ): BigDecimal =
        dsl
            .select(
                DSL.coalesce(
                    DSL.sum(
                        DSL
                            .`when`(JOURNAL_LINE.DIRECTION.eq("DEBIT"), JOURNAL_LINE.AMOUNT)
                            .otherwise(JOURNAL_LINE.AMOUNT.neg()),
                    ),
                    BigDecimal.ZERO,
                ),
            ).from(JOURNAL_LINE)
            .where(JOURNAL_LINE.ORGANISATION_ID.eq(treasury.tenant.id))
            .and(JOURNAL_LINE.GL_ACCOUNT_ID.eq(account))
            .fetchSingle()
            .value1()
            .stripTrailingZeros()

    private fun set(
        society: Society,
        roles: Map<AccountRole, UUID>,
    ): UUID =
        approvedMappingSet(
            context.getBean(AccountMappingSetService::class.java),
            tills.payments.ledger(society.tenant),
            roles,
        ).id

    private fun approveRules(society: Society) {
        val transit = AccountRole.TRANSIT
        rule(society, "TRANSFER_SENT", transit to "TRANSIT_IN", SETTLEMENT to "MONEY_SENT")
        rule(society, "VAULT_CASH_SENT", transit to "TRANSIT_IN", CASH to "MONEY_SENT")
        rule(society, "TRANSFER_RECEIVED", SETTLEMENT to IN, transit to "TRANSIT_OUT")
        rule(society, "VAULT_CASH_RECEIVED", CASH to IN, transit to "TRANSIT_OUT")
    }

    private fun rule(
        society: Society,
        event: String,
        debit: Pair<AccountRole, String>,
        credit: Pair<AccountRole, String>,
    ) = tills.approveRule(
        society.tenant,
        society.today,
        event,
        listOf(
            roleLeg(1, PostingSide.DEBIT, debit.first).copy(amountSource = debit.second),
            roleLeg(2, PostingSide.CREDIT, credit.first).copy(amountSource = credit.second),
        ),
    )

    private companion object {
        val SETTLEMENT = AccountRole.SETTLEMENT
        val CASH = AccountRole.CASH
        const val IN = "MONEY_RECEIVED"
        const val DIGEST_BYTES = 32
    }
}

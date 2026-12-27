package com.finaxis.platform.payments.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.ACCOUNTING_FISCAL_PERIOD
import com.finaxis.platform.member.MemberSchemaFixture
import com.finaxis.platform.payments.PaymentFixture.Tenant
import com.finaxis.platform.payments.TillFixture
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.dao.DataAccessException
import org.springframework.test.context.TestConstructor
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The table `V122` creates (#580; ERD "Cheques"): each refusal by the constraint's name and
 * SQLSTATE, and the application role's privileges. A row is the valid one of its helper with the
 * columns a case changes, written through the application's connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ChequeSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
) {
    private val fixture = TillFixture(context, dsl)
    private val ledger = JournalSchemaFixture(dsl)
    private val members = MemberSchemaFixture(dsl)
    private val now = OffsetDateTime.now()

    /** A tenant with a cheque's receipt, a payout and the bank account of both. */
    private data class Drawer(
        val id: UUID,
        val branch: UUID,
        val member: UUID,
        val account: UUID,
        val journal: UUID,
        val receipt: UUID,
        val payout: UUID,
    )

    @Test
    fun `a cheque has one receipt or one payout, and a leaf of ours is used once`() {
        val at = drawer()
        received(at)
        assertRefused("uq_cheque_receipt", UNIQUE) { received(at) }
        val stopped =
            arrayOf(
                "status" to "CANCELLED",
                "settled_on" to TODAY,
                "settled_journal_id" to at.journal,
            )
        issued(at, *stopped)
        listOf("1", "0001").forEach {
            assertRefused("uq_cheque_issued_number", UNIQUE) { issued(at, "cheque_number" to it) }
        }
        issued(at, "cheque_number" to "2")
        assertRefused("uq_cheque_payout_instruction", UNIQUE) {
            issued(at, "cheque_number" to "3")
        }
    }

    @Test
    fun `a cheque says which way it goes and what became of it`() {
        val at = drawer()
        val bounced =
            arrayOf<Pair<String, Any?>>(
                "status" to "BOUNCED",
                "settled_on" to TODAY,
                "settled_journal_id" to at.journal,
                "bounce_reason" to "OTHER",
            )
        listOf(
            "status" to arrayOf<Pair<String, Any?>>("status" to "ISSUED"),
            "subject" to arrayOf("receipt_id" to null),
            "subject" to arrayOf("payout_instruction_id" to at.payout),
            "number" to arrayOf("cheque_number" to "12-3"),
            "drawer" to arrayOf("bank_code" to null),
            "drawer" to arrayOf("bank_code" to "b"),
            "drawer" to arrayOf("drawer_enc" to ""),
            "settled" to arrayOf("settled_on" to TODAY),
            "settled" to arrayOf("status" to "CLEARED", "settled_on" to TODAY),
            "bounced" to bounced + ("bounce_reason" to null),
            "bounced" to bounced + ("bounce_reason" to "LOST"),
            "bounced" to arrayOf("bounce_reason" to "OTHER"),
            "bounce_fee" to arrayOf("bounce_fee" to BigDecimal.TEN),
            "bounce_fee" to bounced + ("bounce_fee" to BigDecimal.ZERO),
            "bounce_fee" to bounced + ("bounce_fee_paid" to BigDecimal.ONE),
            "row_version" to arrayOf("row_version" to -1),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_cheque_$suffix", CHECK) { received(at, *changes) }
        }
        assertRefused("chk_cheque_drawer", CHECK) { issued(at, "bank_code" to "01") }
        issued(at, "status" to "PRESENTED", "settled_on" to TODAY)
        val fee = arrayOf("bounce_fee" to BigDecimal.TEN, "bounce_fee_paid" to BigDecimal.TEN)
        received(at, *bounced, *fee)
    }

    @Test
    fun `the money of a cheque alone may arrive after the day it was recorded`() {
        val at = drawer()
        receipt(at.id, at.branch, at.member, at.account, at.journal, "value_date" to LATER)
        assertRefused("chk_receipt_value_date", CHECK) {
            receipt(
                at.id,
                at.branch,
                at.member,
                at.account,
                at.journal,
                "value_date" to LATER,
                "channel" to "BANK",
                "status" to "ALLOCATED",
                "split_by" to "PRIORITY",
            )
        }
    }

    @Test
    fun `what a cheque names is its own tenant's`() {
        val at = drawer()
        val foreign = drawer()
        mapOf(
            "receipt" to ("receipt_id" to foreign.receipt),
            "settlement_account" to ("settlement_account_id" to foreign.account),
        ).forEach { (suffix, change) ->
            assertRefused("fk_cheque_$suffix", FOREIGN_KEY) { received(at, change) }
        }
        assertRefused("fk_cheque_payout_instruction", FOREIGN_KEY) {
            issued(at, "payout_instruction_id" to foreign.payout)
        }
        assertRefused("fk_cheque_settled_journal", FOREIGN_KEY) {
            received(
                at,
                "status" to "CLEARED",
                "settled_on" to TODAY,
                "settled_journal_id" to foreign.journal,
            )
        }
    }

    @Test
    fun `the application role rewrites nothing the paper says and deletes nothing`() {
        received(drawer())
        listOf(
            "UPDATE public.cheque SET cheque_number = cheque_number",
            "UPDATE public.cheque SET bank_code = bank_code",
            "UPDATE public.cheque SET cheque_date = cheque_date",
            "UPDATE public.cheque SET receipt_id = receipt_id",
            "UPDATE public.cheque SET settlement_account_id = settlement_account_id",
            "DELETE FROM public.cheque",
        ).forEach { statement -> assertPrivilegeRefused(statement) { dsl.execute(statement) } }
    }

    private fun drawer(): Drawer {
        val tenant = fixture.society().tenant
        val member = members.member(tenant.id, tenant.branch, MemberSchemaFixture.Row("M-0001"))
        val journal = journal(tenant)
        val account = account(tenant)
        return Drawer(
            id = tenant.id,
            branch = tenant.branch,
            member = member,
            account = account,
            journal = journal,
            receipt = receipt(tenant.id, tenant.branch, member, account, journal),
            payout =
                insert(
                    "payout_instruction",
                    tenant.id,
                    mapOf(
                        "payout_number" to "P00000001",
                        "source_module" to "loans",
                        "source_reference" to "loan-1",
                        "member_id" to member,
                        "branch_id" to tenant.branch,
                        "amount" to BigDecimal.TEN,
                        "currency_code" to "KES",
                        "channel" to "CHEQUE",
                        "source_journal_id" to journal,
                        "status" to "PENDING",
                        "proposed_by" to tenant.maker,
                        "proposed_at" to now,
                    ),
                ),
        )
    }

    private fun account(tenant: Tenant): UUID =
        insert(
            "settlement_account",
            tenant.id,
            mapOf(
                "code" to "MAIN",
                "name" to "Main",
                "kind" to "BANK",
                "branch_id" to tenant.branch,
                "currency_code" to "KES",
                "mapping_set_id" to tenant.mappingSet,
                "gl_account_id" to tenant.glAccount,
                "statement_expected" to false,
                "status" to "PENDING",
                "proposed_by" to tenant.maker,
                "proposed_at" to now,
            ),
        )

    @Suppress("LongParameterList") // What a receipt names.
    private fun receipt(
        organisation: UUID,
        branch: UUID,
        member: UUID,
        account: UUID,
        journal: UUID,
        vararg changes: Pair<String, Any?>,
    ): UUID {
        val number = dsl.fetchCount(DSL.table(DSL.name("receipt"))) + 1
        return insert(
            "receipt",
            organisation,
            mapOf<String, Any?>(
                "receipt_number" to "R" + number.toString().padStart(8, '0'),
                "channel" to "CHEQUE",
                "branch_id" to branch,
                "settlement_account_id" to account,
                "member_id" to member,
                "amount" to BigDecimal.TEN,
                "currency_code" to "KES",
                "business_date" to TODAY,
                "value_date" to TODAY,
                "external_reference" to "CHQ$number",
                "source" to "CAPTURED",
                "status" to "UNCLEARED",
                "settlement_journal_id" to journal,
            ) + changes,
        )
    }

    private fun journal(tenant: Tenant): UUID =
        ledger.insertBalancedJournal(
            JournalSchemaFixture.Tenant(
                organisationId = tenant.id,
                branchId = tenant.branch,
                fiscalPeriodId =
                    dsl
                        .selectFrom(ACCOUNTING_FISCAL_PERIOD)
                        .where(ACCOUNTING_FISCAL_PERIOD.ORGANISATION_ID.eq(tenant.id))
                        .fetchSingle()
                        .id!!,
                debitAccountId = tenant.glAccount,
                creditAccountId = ledger.insertAccount(tenant.id, "2010", "LIABILITY"),
            ),
        )

    private fun received(
        at: Drawer,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "cheque",
            at.id,
            mapOf<String, Any?>(
                "direction" to "IN",
                "status" to "RECEIVED",
                "receipt_id" to at.receipt,
                "settlement_account_id" to at.account,
                "cheque_number" to "1",
                "bank_code" to "01",
                "cheque_date" to TODAY,
            ) + changes,
        )

    private fun issued(
        at: Drawer,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "cheque",
            at.id,
            mapOf<String, Any?>(
                "direction" to "OUT",
                "status" to "ISSUED",
                "payout_instruction_id" to at.payout,
                "settlement_account_id" to at.account,
                "cheque_number" to "1",
                "cheque_date" to TODAY,
            ) + changes,
        )

    private fun insert(
        table: String,
        tenant: UUID,
        row: Map<String, Any?>,
    ): UUID {
        val id = uuidV7()
        val values =
            row +
                mapOf(
                    "created_at" to now,
                    "updated_at" to now,
                    "id" to id,
                    "organisation_id" to tenant,
                )
        dsl
            .insertInto(DSL.table(DSL.name(table)))
            .columns(values.keys.map { DSL.field(DSL.name(it)) })
            .values(values.values.map { DSL.value(it) })
            .execute()
        return id
    }

    private fun assertRefused(
        constraint: String,
        sqlState: String,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (ex: DataAccessException) {
            val cause = ex.mostSpecificCause as PSQLException
            assertEquals(constraint, cause.serverErrorMessage?.constraint, cause.message)
            assertEquals(sqlState, cause.sqlState, cause.message)
            return
        }
        fail("expected $constraint")
    }

    private companion object {
        const val CHECK = "23514"
        const val UNIQUE = "23505"
        const val FOREIGN_KEY = "23503"
        val TODAY: LocalDate = LocalDate.of(2027, 1, 4)
        val LATER: LocalDate = LocalDate.of(2027, 1, 6)
    }
}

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
 * The tables `V117` creates (#573; ERD "Receipts"): each refusal by the constraint's name
 * and SQLSTATE, and the application role's privileges. A row is the valid one of its helper with
 * the columns a case changes, written through the application's connection, the role production
 * runs as.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ReceiptSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
) {
    private val fixture = TillFixture(context, dsl)
    private val ledger = JournalSchemaFixture(dsl)
    private val members = MemberSchemaFixture(dsl)
    private val now = OffsetDateTime.now()

    /** A tenant with a member, an account money comes to and the journal that says it came. */
    private data class Receiver(
        val id: UUID,
        val branch: UUID,
        val maker: UUID,
        val checker: UUID,
        val member: UUID,
        val account: UUID,
        val journal: UUID,
    )

    @Test
    fun `money is received once for each reference of its account, or of the tenant's own acts`() {
        val at = receiver()
        receipt(at)
        assertRefused("uq_receipt_settlement_reference", UNIQUE) {
            receipt(at, "receipt_number" to "R00000002")
        }
        assertRefused("uq_receipt_number", UNIQUE) {
            receipt(at, "external_reference" to "FT2")
        }
        val internal = arrayOf("channel" to "INTERNAL", "settlement_account_id" to null)
        receipt(at, *internal, "receipt_number" to "R00000003")
        assertRefused("uq_receipt_internal_reference", UNIQUE) {
            receipt(at, *internal, "receipt_number" to "R00000004")
        }
        // A cheque that bounced may be presented again, once.
        val cheque = arrayOf("channel" to "CHEQUE", "external_reference" to "CHQ1")
        val bounced = arrayOf("status" to "BOUNCED", "split_by" to null)
        receipt(at, *cheque, *bounced, "receipt_number" to "R00000005")
        receipt(at, *cheque, "receipt_number" to "R00000006")
        assertRefused("uq_receipt_settlement_reference", UNIQUE) {
            receipt(at, *cheque, "receipt_number" to "R00000007")
        }
    }

    @Test
    fun `a receipt says where its money is, whose it is and how it was split`() {
        val at = receiver()
        listOf(
            "number" to listOf("receipt_number" to "42"),
            "amount" to listOf("amount" to BigDecimal.ZERO),
            "currency" to listOf("currency_code" to "kes"),
            "channel" to listOf("channel" to "POST"),
            "place" to listOf("channel" to "CASH"),
            "place" to listOf("settlement_account_id" to null),
            "place" to listOf("channel" to "CHECK_OFF"),
            "value_date" to listOf("value_date" to TODAY.plusDays(1)),
            "external_reference" to listOf("external_reference" to " "),
            "payer_reference_enc" to listOf("payer_reference_enc" to ""),
            "source" to listOf("source" to "TYPED"),
            "status" to listOf("status" to "LOST", "split_by" to null),
            "payer" to listOf("member_id" to null),
            "payer" to listOf("status" to "SPLIT", "split_by" to null),
            "split_by" to listOf("split_by" to null),
            "split_by" to listOf("split_by" to "GUESS"),
            "split_by" to listOf("status" to "UNCLEARED"),
            "settlement_journal" to listOf("settlement_journal_id" to null),
            "reversed" to listOf("reversed_at" to now),
            "reversed" to listOf("status" to "REVERSED"),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_receipt_$suffix", CHECK) {
                receipt(at, *changes.toTypedArray())
            }
        }
        // Nobody knows whose this is yet.
        receipt(at, "status" to "IN_SUSPENSE", "split_by" to null, "member_id" to null)
    }

    @Test
    fun `a part has a place in its receipt, and is undone with its journal`() {
        val at = receiver()
        val receipt = receipt(at)
        part(at, receipt)
        assertRefused("uq_receipt_allocation_sequence", UNIQUE) { part(at, receipt) }
        listOf(
            "sequence" to listOf("sequence" to 0),
            "obligation_type" to listOf("obligation_type" to "GIFT"),
            "obligation_reference" to listOf("obligation_reference" to " "),
            "amount" to listOf("amount" to BigDecimal.ZERO),
            "reversal" to listOf("reversed_at" to now),
            "reversal" to listOf("reversal_journal_id" to at.journal),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_receipt_allocation_$suffix", CHECK) {
                part(at, receipt, *changes.toTypedArray())
            }
        }
    }

    @Test
    fun `a receipt has one request to undo it at a time, and the row says who decided`() {
        val at = receiver()
        val receipt = receipt(at)
        reversal(at, receipt)
        assertRefused("uq_receipt_reversal_pending", UNIQUE) { reversal(at, receipt) }
        val approved = decided("APPROVED", at.checker) + ("outcome" to "REVERSED")
        val rejected = decided("REJECTED", at.checker) + ("decision_reason" to "No")
        reversal(at, receipt, *approved)
        reversal(at, receipt, *rejected)
        listOf(
            "request_reason" to arrayOf<Pair<String, Any?>>("request_reason" to " "),
            "status" to decided("DONE", at.checker),
            "outcome" to decided("APPROVED", at.checker),
            "outcome" to approved + ("outcome" to "LOST"),
            "outcome" to rejected + ("outcome" to "REVERSED"),
            "decision" to arrayOf<Pair<String, Any?>>("decided_by" to at.checker),
            "decision_reason" to decided("REJECTED", at.checker),
            "decision_reason" to rejected + ("decision_reason" to " "),
            "second_actor" to rejected + ("decided_by" to at.maker),
            "withdrawn" to decided("WITHDRAWN", at.checker),
            "self_approved" to approved + ("decided_by" to at.maker),
            "self_approved" to approved + ("self_approved" to true),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_receipt_reversal_$suffix", CHECK) {
                reversal(at, receipt, *changes)
            }
        }
    }

    @Test
    fun `what a receipt names is its own tenant's`() {
        val at = receiver()
        val foreign = receiver()
        val theirs = receipt(foreign)
        mapOf(
            "member" to ("member_id" to foreign.member),
            "branch" to ("branch_id" to foreign.branch),
            "settlement_account" to ("settlement_account_id" to foreign.account),
            "settlement_journal" to ("settlement_journal_id" to foreign.journal),
        ).forEach { (suffix, change) ->
            assertRefused("fk_receipt_$suffix", FOREIGN_KEY) { receipt(at, change) }
        }
        assertRefused("fk_receipt_parent", FOREIGN_KEY) {
            receipt(
                at,
                "channel" to "CHECK_OFF",
                "settlement_account_id" to null,
                "settlement_journal_id" to null,
                "parent_receipt_id" to theirs,
            )
        }
        val own = receipt(at)
        assertRefused("fk_receipt_allocation_receipt", FOREIGN_KEY) { part(at, theirs) }
        mapOf(
            "branch" to ("branch_id" to foreign.branch),
            "journal" to ("journal_entry_id" to foreign.journal),
            "clearing_journal" to ("clearing_journal_id" to foreign.journal),
        ).forEach { (suffix, change) ->
            assertRefused("fk_receipt_allocation_$suffix", FOREIGN_KEY) { part(at, own, change) }
        }
        assertRefused("fk_receipt_reversal_receipt", FOREIGN_KEY) { reversal(at, theirs) }
    }

    @Test
    fun `the application role rewrites no money or reference and deletes nothing`() {
        val at = receiver()
        val receipt = receipt(at)
        part(at, receipt)
        reversal(at, receipt)
        listOf(
            "UPDATE public.receipt SET amount = amount + 1",
            "UPDATE public.receipt SET external_reference = external_reference",
            "UPDATE public.receipt SET settlement_account_id = settlement_account_id",
            "UPDATE public.receipt SET settlement_journal_id = settlement_journal_id",
            "UPDATE public.receipt_allocation SET amount = amount + 1",
            "UPDATE public.receipt_allocation SET journal_entry_id = journal_entry_id",
            "UPDATE public.receipt_reversal SET receipt_id = receipt_id",
            "UPDATE public.receipt_reversal SET proposed_by = proposed_by",
            "DELETE FROM public.receipt",
            "DELETE FROM public.receipt_allocation",
            "DELETE FROM public.receipt_reversal",
        ).forEach { statement -> assertPrivilegeRefused(statement) { dsl.execute(statement) } }
    }

    private fun receiver(): Receiver {
        val tenant = fixture.society().tenant
        return Receiver(
            id = tenant.id,
            branch = tenant.branch,
            maker = tenant.maker,
            checker = tenant.checker,
            member =
                members.member(tenant.id, tenant.branch, MemberSchemaFixture.Row("M-0001")),
            account =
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
                ),
            journal = journal(tenant),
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

    private fun decided(
        status: String,
        by: UUID,
    ): Array<Pair<String, Any?>> =
        arrayOf("status" to status, "decided_by" to by, "decided_at" to now)

    private fun receipt(
        at: Receiver,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "receipt",
            at.id,
            mapOf<String, Any?>(
                "receipt_number" to "R00000001",
                "channel" to "BANK",
                "branch_id" to at.branch,
                "settlement_account_id" to at.account,
                "member_id" to at.member,
                "amount" to BigDecimal.TEN,
                "currency_code" to "KES",
                "business_date" to TODAY,
                "value_date" to TODAY,
                "external_reference" to "FT1",
                "source" to "CAPTURED",
                "status" to "ALLOCATED",
                "split_by" to "PRIORITY",
                "settlement_journal_id" to at.journal,
            ) + changes,
        )

    private fun part(
        at: Receiver,
        receipt: UUID,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "receipt_allocation",
            at.id,
            mapOf<String, Any?>(
                "receipt_id" to receipt,
                "sequence" to 1,
                "obligation_type" to "LOAN",
                "obligation_reference" to "loan-1",
                "branch_id" to at.branch,
                "amount" to BigDecimal.TEN,
                "journal_entry_id" to at.journal,
            ) + changes,
        )

    private fun reversal(
        at: Receiver,
        receipt: UUID,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "receipt_reversal",
            at.id,
            mapOf<String, Any?>(
                "receipt_id" to receipt,
                "request_reason" to "Wrong member",
                "status" to "PENDING",
                "proposed_by" to at.maker,
                "proposed_at" to now,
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
    }
}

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
 * The table `V120` creates (#578; ERD "Teller approvals"): each refusal by the constraint's name
 * and SQLSTATE, and the application role's privileges. A row is the valid one of its helper with
 * the columns a case changes, written through the application's connection, the role production
 * runs as.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TellerSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
) {
    private val fixture = TillFixture(context, dsl)
    private val ledger = JournalSchemaFixture(dsl)
    private val members = MemberSchemaFixture(dsl)
    private val now = OffsetDateTime.now()

    /** A tenant with an open till, a member, and a receipt and a payout of theirs. */
    private data class Counter(
        val id: UUID,
        val maker: UUID,
        val checker: UUID,
        val session: UUID,
        val member: UUID,
        val receipt: UUID,
        val payout: UUID,
    )

    @Test
    fun `an approval is one thing, and the row says who decided`() {
        val at = counter()
        val approved = decided("APPROVED", at.checker)
        val rejected = decided("REJECTED", at.checker) + ("decision_reason" to "No")
        val used = decided("USED", at.checker) + ("receipt_id" to at.receipt)
        val own = arrayOf("decided_by" to at.maker, "self_approved" to true)
        approval(at)
        approval(at)
        approval(at, *approved)
        approval(at, *approved, *own)
        approval(at, *rejected)
        approval(at, "status" to "EXPIRED")
        approval(at, *decided("EXPIRED", at.checker))
        approval(at, *decided("WITHDRAWN", at.maker))
        listOf(
            "operation" to arrayOf<Pair<String, Any?>>("operation" to "SALE"),
            "subject" to arrayOf("operation" to "PAYOUT"),
            "subject" to arrayOf("payout_instruction_id" to at.payout),
            "subject" to approved + ("receipt_id" to at.receipt),
            "subject" to decided("USED", at.checker),
            "amount" to arrayOf("amount" to BigDecimal.ZERO),
            "currency" to arrayOf("currency_code" to "kes"),
            "decision" to arrayOf("status" to "APPROVED"),
            "decision" to arrayOf("decided_by" to at.checker, "decided_at" to now),
            "decision_reason" to decided("REJECTED", at.checker),
            "decision_reason" to approved + ("decision_reason" to "Yes"),
            "second_actor" to rejected + ("decided_by" to at.maker),
            "withdrawn" to decided("WITHDRAWN", at.checker),
            "self_approved" to approved + ("decided_by" to at.maker),
            "self_approved" to approved + ("self_approved" to true),
            "self_approved" to used + own.first(),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_teller_approval_$suffix", CHECK) { approval(at, *changes) }
        }
    }

    @Test
    fun `a payout is asked for once at a time, and a receipt uses one approval`() {
        val at = counter()
        val payout = arrayOf("operation" to "PAYOUT", "payout_instruction_id" to at.payout)
        approval(at, *payout, *decided("USED", at.checker))
        approval(at, *payout)
        listOf(emptyArray(), decided("APPROVED", at.checker)).forEach {
            assertRefused("uq_teller_approval_live_payout", UNIQUE) { approval(at, *payout, *it) }
        }
        val used = decided("USED", at.checker) + ("receipt_id" to at.receipt)
        approval(at, *used)
        assertRefused("uq_teller_approval_receipt", UNIQUE) { approval(at, *used) }
    }

    @Test
    fun `what an approval names is its own tenant's`() {
        val at = counter()
        val foreign = counter()
        listOf(
            "session" to arrayOf<Pair<String, Any?>>("till_session_id" to foreign.session),
            "member" to arrayOf("member_id" to foreign.member),
            "payout" to
                arrayOf("operation" to "PAYOUT", "payout_instruction_id" to foreign.payout),
            "receipt" to decided("USED", at.checker) + ("receipt_id" to foreign.receipt),
        ).forEach { (suffix, changes) ->
            assertRefused("fk_teller_approval_$suffix", FOREIGN_KEY) { approval(at, *changes) }
        }
    }

    @Test
    fun `the application role rewrites nothing that was asked and deletes nothing`() {
        approval(counter())
        listOf(
            "UPDATE public.teller_approval SET amount = amount + 1",
            "UPDATE public.teller_approval SET member_id = member_id",
            "UPDATE public.teller_approval SET operation = operation",
            "UPDATE public.teller_approval SET payout_instruction_id = payout_instruction_id",
            "UPDATE public.teller_approval SET proposed_by = proposed_by",
            "UPDATE public.teller_approval SET till_session_id = till_session_id",
            "DELETE FROM public.teller_approval",
        ).forEach { statement -> assertPrivilegeRefused(statement) { dsl.execute(statement) } }
    }

    private fun counter(): Counter {
        val society = fixture.society()
        val tenant = society.tenant
        val journal = journal(tenant)
        val member = members.member(tenant.id, tenant.branch, MemberSchemaFixture.Row("M-0001"))
        return Counter(
            id = tenant.id,
            maker = tenant.maker,
            checker = tenant.checker,
            session = fixture.open(society, society.till, tenant.maker).id,
            member = member,
            receipt = receipt(tenant, member, journal),
            payout = payout(tenant, member, journal),
        )
    }

    /** A receipt of the tenant's own acts, so that it needs no till. */
    private fun receipt(
        tenant: Tenant,
        member: UUID,
        journal: UUID,
    ): UUID =
        insert(
            "receipt",
            tenant.id,
            mapOf(
                "receipt_number" to "R00000001",
                "channel" to "INTERNAL",
                "branch_id" to tenant.branch,
                "member_id" to member,
                "amount" to BigDecimal.TEN,
                "currency_code" to "KES",
                "business_date" to TODAY,
                "value_date" to TODAY,
                "external_reference" to "S1",
                "source" to "CAPTURED",
                "status" to "ALLOCATED",
                "split_by" to "PRIORITY",
                "settlement_journal_id" to journal,
            ),
        )

    private fun payout(
        tenant: Tenant,
        member: UUID,
        journal: UUID,
    ): UUID =
        insert(
            "payout_instruction",
            tenant.id,
            mapOf(
                "payout_number" to "P00000001",
                "source_module" to "test",
                "source_reference" to "loan-1",
                "member_id" to member,
                "branch_id" to tenant.branch,
                "amount" to BigDecimal.TEN,
                "currency_code" to "KES",
                "channel" to "CASH",
                "source_journal_id" to journal,
                "status" to "PENDING",
                "proposed_by" to tenant.maker,
                "proposed_at" to now,
            ),
        )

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

    private fun approval(
        at: Counter,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "teller_approval",
            at.id,
            mapOf<String, Any?>(
                "till_session_id" to at.session,
                "operation" to "RECEIPT",
                "member_id" to at.member,
                "amount" to BigDecimal.TEN,
                "currency_code" to "KES",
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

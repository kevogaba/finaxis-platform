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
import org.jooq.JSONB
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
 * The tables `V119` creates (#577; ERD "Suspense"): each refusal by the constraint's name
 * and SQLSTATE, and the application role's privileges. A row is the valid one of its helper with
 * the columns a case changes, written through the application's connection, the role production
 * runs as.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class SuspenseSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
) {
    private val fixture = TillFixture(context, dsl)
    private val ledger = JournalSchemaFixture(dsl)
    private val members = MemberSchemaFixture(dsl)
    private val now = OffsetDateTime.now()

    /** A tenant with a member, a receipt of money nobody recognises and its journal. */
    private data class Receiver(
        val id: UUID,
        val branch: UUID,
        val maker: UUID,
        val checker: UUID,
        val member: UUID,
        val receipt: UUID,
        val journal: UUID,
    )

    @Test
    fun `the money of a receipt waits once at a time, with its days and its journals`() {
        val at = receiver()
        item(at)
        assertRefused("uq_suspense_item_open", UNIQUE) { item(at) }
        val closed =
            arrayOf(
                "status" to "IDENTIFIED",
                "closed_on" to TODAY,
                "release_journal_id" to at.journal,
            )
        item(at, *closed)
        item(at, *closed, "status" to "REFUNDED")
        item(at, *closed, "status" to "REVERSED")
        listOf(
            "amount" to listOf("amount" to BigDecimal.ZERO),
            "currency" to listOf("currency_code" to "kes"),
            "status" to closed.toList() + ("status" to "LOST"),
            "closed" to listOf("closed_on" to TODAY),
            "closed" to listOf("status" to "IDENTIFIED"),
            "closed" to closed.toList() + ("release_journal_id" to null),
            "dates" to listOf("resolve_by" to TODAY.minusDays(1)),
            "dates" to listOf("resolve_by" to TODAY.plusDays(2), "escalate_on" to TODAY),
            "dates" to closed.toList() + ("closed_on" to TODAY.minusDays(1)),
            "escalated" to listOf("escalated_on" to TODAY),
            "escalated" to listOf("escalate_on" to TODAY, "escalated_on" to TODAY),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_suspense_item_$suffix", CHECK) {
                item(at, *changes.toTypedArray())
            }
        }
    }

    @Test
    fun `what was said of an item is one thing, and the row says who decided`() {
        val at = receiver()
        val item = item(at)
        resolution(at, item)
        assertRefused("uq_suspense_resolution_pending", UNIQUE) { resolution(at, item) }
        val approved = decided("APPROVED", at.checker)
        val rejected = decided("REJECTED", at.checker) + ("decision_reason" to "No")
        resolution(at, item, *approved)
        resolution(at, item, *rejected)
        resolution(at, item, *approved, "decided_by" to at.maker, "self_approved" to true)
        val refund =
            arrayOf<Pair<String, Any?>>(
                "kind" to "REFUND",
                "member_id" to null,
                "refund_reference" to "RV1",
            )
        resolution(at, item, *approved, *refund)
        val parts = JSONB.jsonb("[{}]")
        resolution(at, item, *approved, "split" to parts)
        resolution(at, item, *approved, "split" to JSONB.jsonb("[]"))
        listOf(
            "facts" to arrayOf<Pair<String, Any?>>("kind" to "GUESS"),
            "facts" to arrayOf("member_id" to null),
            "facts" to arrayOf("refund_reference" to "RV1"),
            "facts" to refund + ("split" to parts),
            // An employer's money names the employer, and nothing else (V123, #581).
            "facts" to arrayOf("kind" to "EMPLOYER", "member_id" to null),
            "facts" to arrayOf("employer_id" to uuidV7()),
            "split" to arrayOf("split" to JSONB.jsonb(List(51) { "{}" }.toString())),
            "split" to arrayOf("split" to JSONB.jsonb("{}")),
            "refund_reference" to refund + ("refund_reference" to " "),
            "request_reason" to arrayOf("request_reason" to " "),
            "status" to decided("DONE", at.checker),
            "decision" to arrayOf("decided_by" to at.checker),
            "decision_reason" to decided("REJECTED", at.checker),
            "decision_reason" to approved + ("decision_reason" to "Yes"),
            "second_actor" to rejected + ("decided_by" to at.maker),
            "withdrawn" to decided("WITHDRAWN", at.checker),
            "self_approved" to approved + ("decided_by" to at.maker),
            "self_approved" to approved + ("self_approved" to true),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_suspense_resolution_$suffix", CHECK) {
                resolution(at, item, *changes)
            }
        }
    }

    @Test
    fun `what an item names is its own tenant's`() {
        val at = receiver()
        val foreign = receiver()
        mapOf(
            "receipt" to ("receipt_id" to foreign.receipt),
            "branch" to ("branch_id" to foreign.branch),
            "former_member" to ("former_member_id" to foreign.member),
            "opening_journal" to ("opening_journal_id" to foreign.journal),
        ).forEach { (suffix, change) ->
            assertRefused("fk_suspense_item_$suffix", FOREIGN_KEY) { item(at, change) }
        }
        assertRefused("fk_suspense_item_release_journal", FOREIGN_KEY) {
            item(
                at,
                "status" to "REFUNDED",
                "closed_on" to TODAY,
                "release_journal_id" to foreign.journal,
            )
        }
        val own = item(at)
        val theirs = item(foreign)
        assertRefused("fk_suspense_resolution_item", FOREIGN_KEY) { resolution(at, theirs) }
        assertRefused("fk_suspense_resolution_member", FOREIGN_KEY) {
            resolution(at, own, "member_id" to foreign.member)
        }
    }

    @Test
    fun `the application role rewrites no claim or money and deletes nothing`() {
        val at = receiver()
        resolution(at, item(at))
        listOf(
            "UPDATE public.suspense_item SET amount = amount + 1",
            "UPDATE public.suspense_item SET receipt_id = receipt_id",
            "UPDATE public.suspense_item SET escalate_on = escalate_on",
            "UPDATE public.suspense_item SET opening_journal_id = opening_journal_id",
            "UPDATE public.suspense_resolution SET member_id = member_id",
            "UPDATE public.suspense_resolution SET split = split",
            "UPDATE public.suspense_resolution SET refund_reference = refund_reference",
            "UPDATE public.suspense_resolution SET proposed_by = proposed_by",
            "DELETE FROM public.suspense_item",
            "DELETE FROM public.suspense_resolution",
        ).forEach { statement -> assertPrivilegeRefused(statement) { dsl.execute(statement) } }
    }

    private fun receiver(): Receiver {
        val tenant = fixture.society().tenant
        val journal = journal(tenant)
        return Receiver(
            id = tenant.id,
            branch = tenant.branch,
            maker = tenant.maker,
            checker = tenant.checker,
            member =
                members.member(tenant.id, tenant.branch, MemberSchemaFixture.Row("M-0001")),
            receipt = receipt(tenant, journal),
            journal = journal,
        )
    }

    /** A receipt of the tenant's own acts, so that it needs no account. */
    private fun receipt(
        tenant: Tenant,
        journal: UUID,
    ): UUID =
        insert(
            "receipt",
            tenant.id,
            mapOf(
                "receipt_number" to "R00000001",
                "channel" to "INTERNAL",
                "branch_id" to tenant.branch,
                "amount" to BigDecimal.TEN,
                "currency_code" to "KES",
                "business_date" to TODAY,
                "value_date" to TODAY,
                "external_reference" to "FT1",
                "source" to "CAPTURED",
                "status" to "IN_SUSPENSE",
                "settlement_journal_id" to journal,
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

    private fun item(
        at: Receiver,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "suspense_item",
            at.id,
            mapOf<String, Any?>(
                "receipt_id" to at.receipt,
                "branch_id" to at.branch,
                "amount" to BigDecimal.TEN,
                "currency_code" to "KES",
                "status" to "OPEN",
                "opened_on" to TODAY,
                "opening_journal_id" to at.journal,
            ) + changes,
        )

    private fun resolution(
        at: Receiver,
        item: UUID,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "suspense_resolution",
            at.id,
            mapOf<String, Any?>(
                "suspense_item_id" to item,
                "kind" to "IDENTIFY",
                "member_id" to at.member,
                "request_reason" to "They showed the slip",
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

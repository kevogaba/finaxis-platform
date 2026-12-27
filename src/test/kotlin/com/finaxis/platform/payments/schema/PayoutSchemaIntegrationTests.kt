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
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The tables `V116` creates (#572; ERD "Payouts"): each refusal by the constraint's name
 * and SQLSTATE, and the application role's privileges. A row is the valid one of its helper with
 * the columns a case changes, written through the application's connection, the role production
 * runs as.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PayoutSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
) {
    private val fixture = TillFixture(context, dsl)
    private val ledger = JournalSchemaFixture(dsl)
    private val members = MemberSchemaFixture(dsl)
    private val now = OffsetDateTime.now()

    /** A tenant with a member, an account to pay from and a journal that owes them. */
    private data class Payer(
        val id: UUID,
        val branch: UUID,
        val maker: UUID,
        val checker: UUID,
        val member: UUID,
        val profile: UUID,
        val account: UUID,
        val journal: UUID,
    )

    @Test
    fun `a member has one proposed and one approved account for a channel, and prefers one`() {
        val payer = payer()
        account(payer)
        assertRefused("uq_member_payout_account_pending", UNIQUE) { account(payer) }
        account(payer, "channel" to "MOBILE_MONEY")
        account(payer, *approvedBy(payer.checker))
        assertRefused("uq_member_payout_account_approved", UNIQUE) {
            account(payer, *approvedBy(payer.checker), "preferred" to false)
        }
        assertRefused("uq_member_payout_account_preferred", UNIQUE) {
            account(payer, *approvedBy(payer.checker), "channel" to "MOBILE_MONEY")
        }
    }

    @Test
    fun `a payout account says who decided and keeps its details while in use`() {
        val payer = payer()
        val rejected = decided("REJECTED", payer.checker) + ("decision_reason" to "No")
        listOf(
            "channel" to listOf("channel" to "CASH"),
            "beneficiary_enc" to listOf("beneficiary_enc" to null),
            "beneficiary_enc" to listOf("beneficiary_enc" to ""),
            "account_masked" to listOf("account_masked" to ""),
            "decision" to listOf("decided_by" to payer.checker),
            "decision_reason" to decided("REJECTED", payer.checker).toList(),
            "decision_reason" to (rejected + ("decision_reason" to " ")).toList(),
            "second_actor" to
                (decided("REJECTED", payer.maker) + ("decision_reason" to "No")).toList(),
            "withdrawn" to decided("WITHDRAWN", payer.checker).toList(),
            "self_approved" to approvedBy(payer.maker).toList(),
            "self_approved" to
                (approvedBy(payer.checker) + ("self_approved" to true)).toList(),
            "ended" to decided("ENDED", payer.checker).toList(),
            "ended" to listOf("ended_at" to now),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_member_payout_account_$suffix", CHECK) {
                account(payer, *changes.toTypedArray())
            }
        }
    }

    @Test
    fun `a batch is bounded and says how far it came`() {
        val payer = payer()
        val approved = approvedBy(payer.checker)
        listOf(
            "payout_count" to listOf("payout_count" to 0),
            "payout_count" to listOf("payout_count" to 2001),
            "total_amount" to listOf("total_amount" to BigDecimal.ZERO),
            "decision" to listOf("decided_at" to now),
            "decision_reason" to decided("REJECTED", payer.checker).toList(),
            "withdrawn" to decided("WITHDRAWN", payer.checker).toList(),
            "self_approved" to approvedBy(payer.maker).toList(),
            "exported" to (approved + ("status" to "EXPORTED")).toList(),
            "exported" to (approved + ("exported_at" to now)).toList(),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_payout_batch_$suffix", CHECK) {
                batch(payer, *changes.toTypedArray())
            }
        }
        // Every payout failed before the file was made.
        batch(payer, *approved, "status" to "SETTLED")
    }

    @Test
    fun `money is owed once for each source reference, in cash or to an account`() {
        val payer = payer()
        payout(payer)
        assertRefused("uq_payout_instruction_source", UNIQUE) {
            payout(payer, "payout_number" to "P00000002")
        }
        assertRefused("uq_payout_instruction_number", UNIQUE) {
            payout(payer, "source_reference" to "loan-2")
        }
        val approved = decided("APPROVED", payer.checker)
        listOf(
            "number" to listOf("payout_number" to "42"),
            "source_module" to listOf("source_module" to "Loans"),
            "amount" to listOf("amount" to BigDecimal.ZERO),
            "channel" to listOf("channel" to "POST"),
            "decision" to listOf("decided_by" to payer.checker),
            "decision_reason" to decided("CANCELLED", payer.checker).toList(),
            "beneficiary" to approved.toList() + ("payout_batch_id" to batch(payer)),
            "beneficiary" to listOf("beneficiary_enc" to "sealed"),
            "issued" to listOf("issue_journal_id" to payer.journal),
            "external_reference" to listOf("external_reference" to "FT1"),
            "failure" to listOf("failure_code" to "REJECTED"),
        ).forEach { (suffix, changes) ->
            assertRefused("chk_payout_instruction_$suffix", CHECK) {
                payout(payer, *changes.toTypedArray())
            }
        }
    }

    @Test
    fun `what a payout names is its own tenant's and its own member's`() {
        val payer = payer()
        val foreign = payer()
        val stranger = members.member(payer.id, payer.branch, MemberSchemaFixture.Row("M-0002"))
        val theirs = account(payer.copy(member = stranger), *approvedBy(payer.checker))
        val batch = batch(payer, *approvedBy(payer.checker))
        mapOf(
            "member" to listOf("member_id" to foreign.member),
            "branch" to listOf("branch_id" to foreign.branch),
            "source_journal" to listOf("source_journal_id" to foreign.journal),
            "batch" to listOf("payout_batch_id" to batch(foreign)),
            "member_payout_account" to
                decided("APPROVED", payer.checker).toList() +
                listOf(
                    "member_payout_account_id" to theirs,
                    "beneficiary_enc" to "sealed",
                    "payout_batch_id" to batch,
                ),
        ).forEach { (suffix, changes) ->
            assertRefused("fk_payout_instruction_$suffix", FOREIGN_KEY) {
                payout(payer, *changes.toTypedArray())
            }
        }
        assertRefused("fk_payout_batch_settlement_account", FOREIGN_KEY) {
            batch(payer, "settlement_account_id" to foreign.account)
        }
        assertRefused("fk_member_payout_account_member", FOREIGN_KEY) {
            account(payer, "member_id" to foreign.member)
        }
    }

    @Test
    fun `the application role rewrites no amount or owner and deletes nothing`() {
        val payer = payer()
        account(payer)
        batch(payer)
        payout(payer)
        listOf(
            "UPDATE public.member_payout_account SET member_id = member_id",
            "UPDATE public.payout_batch SET total_amount = total_amount + 1",
            "UPDATE public.payout_batch SET settlement_account_id = settlement_account_id",
            "UPDATE public.payout_instruction SET amount = amount + 1",
            "UPDATE public.payout_instruction SET source_journal_id = source_journal_id",
            "DELETE FROM public.member_payout_account",
            "DELETE FROM public.payout_batch",
            "DELETE FROM public.payout_instruction",
        ).forEach { statement -> assertPrivilegeRefused(statement) { dsl.execute(statement) } }
    }

    private fun payer(): Payer {
        val tenant = fixture.society().tenant
        val profile =
            insert(
                "file_profile",
                tenant.id,
                mapOf(
                    "code" to "BULK",
                    "name" to "Bulk",
                    "kind" to "PAYOUT_BATCH",
                    "format" to "CSV",
                    "definition" to JSONB.jsonb("""{"columns": []}"""),
                    "status" to "ACTIVE",
                ),
            )
        val account =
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
        return Payer(
            id = tenant.id,
            branch = tenant.branch,
            maker = tenant.maker,
            checker = tenant.checker,
            member =
                members.member(tenant.id, tenant.branch, MemberSchemaFixture.Row("M-0001")),
            profile = profile,
            account = account,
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

    private fun approvedBy(person: UUID) = decided("APPROVED", person)

    private fun account(
        payer: Payer,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "member_payout_account",
            payer.id,
            mapOf<String, Any?>(
                "member_id" to payer.member,
                "channel" to "BANK",
                "beneficiary_enc" to "sealed",
                "account_masked" to "****4567",
                "preferred" to true,
                "status" to "PENDING",
                "proposed_by" to payer.maker,
                "proposed_at" to now,
            ) + changes,
        )

    private fun batch(
        payer: Payer,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "payout_batch",
            payer.id,
            mapOf<String, Any?>(
                "settlement_account_id" to payer.account,
                "file_profile_id" to payer.profile,
                "payout_count" to 1,
                "total_amount" to BigDecimal.TEN,
                "status" to "PENDING",
                "proposed_by" to payer.maker,
                "proposed_at" to now,
            ) + changes,
        )

    private fun payout(
        payer: Payer,
        vararg changes: Pair<String, Any?>,
    ): UUID =
        insert(
            "payout_instruction",
            payer.id,
            mapOf<String, Any?>(
                "payout_number" to "P00000001",
                "source_module" to "loans",
                "source_reference" to "loan-1",
                "member_id" to payer.member,
                "branch_id" to payer.branch,
                "amount" to BigDecimal.TEN,
                "currency_code" to "KES",
                "channel" to "BANK",
                "source_journal_id" to payer.journal,
                "status" to "PENDING",
                "proposed_by" to payer.maker,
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
    }
}

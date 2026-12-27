package com.finaxis.platform.payments.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.FILE_PROFILE
import com.finaxis.platform.jooq.tables.references.SETTLEMENT_ACCOUNT
import com.finaxis.platform.payments.PaymentFixture
import com.finaxis.platform.payments.PaymentFixture.Tenant
import org.jooq.DSLContext
import org.jooq.JSONB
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
 * The tables `V113` creates (#568; ERD "Profiles and settlement accounts"): each refusal by the
 * constraint's name and SQLSTATE, and the application role's privileges. Every row is written
 * through the application's connection, the role production runs as.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PaymentAccountSchemaIntegrationTests(
    private val dsl: DSLContext,
    context: ApplicationContext,
) {
    private val fixture = PaymentFixture(context, dsl)
    private val approver = uuidV7()

    @Test
    fun `a profile's code is unique per tenant and every column is bounded`() {
        val tenant = fixture.tenant()
        profile(tenant)
        profile(fixture.tenant())

        assertRefused("uq_file_profile_code", UNIQUE) { profile(tenant) }
        listOf(
            "code" to Profile(code = "lower"),
            "code" to Profile(code = "A".repeat(41)),
            "name" to Profile(name = "  "),
            "name" to Profile(name = "x".repeat(201)),
            "kind" to Profile(kind = "OTHER"),
            "format" to Profile(format = "XLSX", definition = "{}"),
            "format" to Profile(format = "MT940", kind = "PAYOUT_BATCH", definition = "{}"),
            "definition" to Profile(definition = "[1]"),
            "definition" to Profile(definition = "{}"),
            "definition" to Profile(format = "MT940"),
            "definition" to Profile(definition = """{"a": "${"x".repeat(MAX_DEFINITION)}"}"""),
            "status" to Profile(status = "DRAFT"),
        ).forEach { (suffix, row) ->
            assertRefused("chk_file_profile_$suffix", CHECK) {
                profile(tenant, row.copy(code = row.code.replace("LAYOUT", "OTHER")))
            }
        }
    }

    @Test
    fun `a code is free again after a refusal and a GL account after a closing`() {
        val tenant = fixture.tenant()
        val other = tenant.copy(glAccount = fixture.settlementAccount(tenant, "1011"))
        account(tenant, Account(status = "REJECTED", reason = "No"))
        account(tenant, Account(status = "WITHDRAWN", decidedBy = tenant.maker))
        account(tenant)

        assertRefused("uq_settlement_account_code", UNIQUE) { account(other) }
        assertRefused("uq_settlement_account_gl_account", UNIQUE) {
            account(tenant, Account(code = "SECOND"))
        }
        account(other, Account(code = "CLOSED", status = "CLOSED"))
        account(other, Account(code = "NEXT"))
        assertRefused("uq_settlement_account_code", UNIQUE) {
            account(other, Account(code = "CLOSED", status = "APPROVED"))
        }
    }

    @Test
    fun `the decision, the second person, the reason and the closing are checked`() {
        val tenant = fixture.tenant()
        val maker = tenant.maker
        listOf(
            "second_actor" to Account(status = "REJECTED", decidedBy = maker, reason = "No"),
            "self_approved" to Account(status = "APPROVED", decidedBy = maker),
            "self_approved" to Account(status = "APPROVED", selfApproved = true),
            "self_approved" to Account(selfApproved = true),
            "withdrawn" to Account(status = "WITHDRAWN"),
            "decision" to Account(decidedBy = approver),
            "decision_reason" to Account(status = "REJECTED"),
            "decision_reason" to Account(status = "REJECTED", reason = "  "),
            "decision_reason" to Account(status = "REJECTED", reason = "x".repeat(501)),
            "decision_reason" to Account(status = "APPROVED", reason = "Fine"),
            "closed" to Account(status = "CLOSED", closed = false),
            "closed" to Account(status = "APPROVED", closed = true),
        ).forEach { (suffix, row) ->
            assertRefused("chk_settlement_account_$suffix", CHECK) { account(tenant, row) }
        }
        account(tenant, Account(status = "APPROVED", decidedBy = maker, selfApproved = true))
    }

    @Test
    fun `the columns are bounded`() {
        val tenant = fixture.tenant()
        listOf(
            "code" to Account(code = "main"),
            "name" to Account(name = " "),
            "kind" to Account(kind = "CASH"),
            "provider_code" to Account(provider = " "),
            "provider_code" to Account(provider = "x".repeat(41)),
            "number" to Account(sealed = "fdk1.1.x"),
            "number" to Account(masked = "**21"),
            "number" to Account(sealed = "fdk1.1.x", masked = "*".repeat(41)),
            "statement_expected" to Account(statementExpected = true),
            "float" to Account(minimum = "-1"),
            "float" to Account(maximum = "-1"),
            "float" to Account(minimum = "2", maximum = "1"),
            "status" to Account(status = "ACTIVE"),
        ).forEach { (suffix, row) ->
            assertRefused("chk_settlement_account_$suffix", CHECK) { account(tenant, row) }
        }
    }

    @Test
    fun `what an account names is its own tenant's, in the GL account's currency`() {
        val tenant = fixture.tenant()
        val foreign = fixture.tenant()
        val profile = profile(foreign)
        listOf(
            "branch" to { account(tenant.copy(branch = foreign.branch)) },
            "mapping_set" to { account(tenant.copy(mappingSet = foreign.mappingSet)) },
            "gl_account" to { account(tenant.copy(glAccount = foreign.glAccount)) },
            "gl_account" to { account(tenant, Account(currency = "USD")) },
            "statement_profile" to { account(tenant, Account(statementProfile = profile)) },
            "payout_profile" to { account(tenant, Account(payoutProfile = profile)) },
        ).forEach { (suffix, insert) ->
            assertRefused("fk_settlement_account_$suffix", FOREIGN_KEY) { val _ = insert() }
        }
    }

    @Test
    fun `the application role rewrites no layout, nothing approved and deletes nothing`() {
        val tenant = fixture.tenant()
        val profile = profile(tenant)
        val account = account(tenant)

        assertPrivilegeRefused("an update of a layout") {
            dsl
                .update(FILE_PROFILE)
                .set(FILE_PROFILE.DEFINITION, JSONB.valueOf(LAYOUT))
                .where(FILE_PROFILE.ID.eq(profile))
                .execute()
        }
        assertPrivilegeRefused("a delete of a profile") {
            dsl.deleteFrom(FILE_PROFILE).where(FILE_PROFILE.ID.eq(profile)).execute()
        }
        assertPrivilegeRefused("an update of the GL account") {
            dsl
                .update(SETTLEMENT_ACCOUNT)
                .set(SETTLEMENT_ACCOUNT.GL_ACCOUNT_ID, tenant.glAccount)
                .where(SETTLEMENT_ACCOUNT.ID.eq(account))
                .execute()
        }
        assertPrivilegeRefused("a delete of an account") {
            dsl
                .deleteFrom(SETTLEMENT_ACCOUNT)
                .where(SETTLEMENT_ACCOUNT.ID.eq(account))
                .execute()
        }
    }

    /** The columns of a profile a test may vary. */
    private data class Profile(
        val code: String = "LAYOUT",
        val name: String = "Statement",
        val kind: String = "STATEMENT",
        val format: String = "CSV",
        val definition: String = LAYOUT,
        val status: String = "ACTIVE",
    )

    /** The columns of an account a test may vary; a decided one is decided by [decidedBy]. */
    private data class Account(
        val code: String = "MAIN",
        val name: String = "Main account",
        val kind: String = "BANK",
        val currency: String = "KES",
        val provider: String? = null,
        val sealed: String? = null,
        val masked: String? = null,
        val statementProfile: UUID? = null,
        val payoutProfile: UUID? = null,
        val statementExpected: Boolean = false,
        val minimum: String? = null,
        val maximum: String? = null,
        val status: String = "PENDING",
        val decidedBy: UUID? = null,
        val reason: String? = null,
        val selfApproved: Boolean = false,
        val closed: Boolean = status == "CLOSED",
    )

    private fun profile(
        tenant: Tenant,
        row: Profile = Profile(),
    ): UUID {
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(FILE_PROFILE)
            .set(FILE_PROFILE.ORGANISATION_ID, tenant.id)
            .set(FILE_PROFILE.CODE, row.code)
            .set(FILE_PROFILE.NAME, row.name)
            .set(FILE_PROFILE.KIND, row.kind)
            .set(FILE_PROFILE.FORMAT, row.format)
            .set(FILE_PROFILE.DEFINITION, JSONB.valueOf(row.definition))
            .set(FILE_PROFILE.STATUS, row.status)
            .set(FILE_PROFILE.CREATED_AT, now)
            .set(FILE_PROFILE.UPDATED_AT, now)
            .returning(FILE_PROFILE.ID)
            .fetchSingle()
            .id!!
    }

    private fun account(
        tenant: Tenant,
        row: Account = Account(),
    ): UUID {
        val decidedBy = row.decidedBy ?: approver.takeIf { row.status != "PENDING" }
        val now = OffsetDateTime.now()
        return dsl
            .insertInto(SETTLEMENT_ACCOUNT)
            .set(SETTLEMENT_ACCOUNT.ORGANISATION_ID, tenant.id)
            .set(SETTLEMENT_ACCOUNT.CODE, row.code)
            .set(SETTLEMENT_ACCOUNT.NAME, row.name)
            .set(SETTLEMENT_ACCOUNT.KIND, row.kind)
            .set(SETTLEMENT_ACCOUNT.BRANCH_ID, tenant.branch)
            .set(SETTLEMENT_ACCOUNT.CURRENCY_CODE, row.currency)
            .set(SETTLEMENT_ACCOUNT.MAPPING_SET_ID, tenant.mappingSet)
            .set(SETTLEMENT_ACCOUNT.GL_ACCOUNT_ID, tenant.glAccount)
            .set(SETTLEMENT_ACCOUNT.PROVIDER_CODE, row.provider)
            .set(SETTLEMENT_ACCOUNT.ACCOUNT_NUMBER_ENC, row.sealed)
            .set(SETTLEMENT_ACCOUNT.ACCOUNT_NUMBER_MASKED, row.masked)
            .set(SETTLEMENT_ACCOUNT.STATEMENT_PROFILE_ID, row.statementProfile)
            .set(SETTLEMENT_ACCOUNT.PAYOUT_PROFILE_ID, row.payoutProfile)
            .set(SETTLEMENT_ACCOUNT.STATEMENT_EXPECTED, row.statementExpected)
            .set(SETTLEMENT_ACCOUNT.FLOAT_MINIMUM, row.minimum?.let(::BigDecimal))
            .set(SETTLEMENT_ACCOUNT.FLOAT_MAXIMUM, row.maximum?.let(::BigDecimal))
            .set(SETTLEMENT_ACCOUNT.STATUS, row.status)
            .set(SETTLEMENT_ACCOUNT.PROPOSED_BY, tenant.maker)
            .set(SETTLEMENT_ACCOUNT.PROPOSED_AT, now)
            .set(SETTLEMENT_ACCOUNT.DECIDED_BY, decidedBy)
            .set(SETTLEMENT_ACCOUNT.DECIDED_AT, decidedBy?.let { now })
            .set(SETTLEMENT_ACCOUNT.DECISION_REASON, row.reason)
            .set(SETTLEMENT_ACCOUNT.SELF_APPROVED, row.selfApproved)
            .set(SETTLEMENT_ACCOUNT.CLOSED_BY, approver.takeIf { row.closed })
            .set(SETTLEMENT_ACCOUNT.CLOSED_AT, now.takeIf { row.closed })
            .set(SETTLEMENT_ACCOUNT.CREATED_AT, now)
            .set(SETTLEMENT_ACCOUNT.UPDATED_AT, now)
            .returning(SETTLEMENT_ACCOUNT.ID)
            .fetchSingle()
            .id!!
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
        const val LAYOUT = """{"columns": []}"""
        const val MAX_DEFINITION = 16_384
        const val CHECK = "23514"
        const val UNIQUE = "23505"
        const val FOREIGN_KEY = "23503"
    }
}

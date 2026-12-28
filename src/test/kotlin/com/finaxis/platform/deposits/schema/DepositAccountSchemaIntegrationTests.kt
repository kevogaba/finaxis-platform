package com.finaxis.platform.deposits.schema

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.schema.JournalSchemaFixture.Companion.assertPrivilegeRefused
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.DepositAccountRecord
import com.finaxis.platform.jooq.tables.records.DepositAccountRequestRecord
import com.finaxis.platform.jooq.tables.records.DepositHoldRecord
import com.finaxis.platform.jooq.tables.records.DepositMovementRecord
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT_REQUEST
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_CONTRIBUTION_PLAN
import com.finaxis.platform.jooq.tables.references.DEPOSIT_HOLD
import com.finaxis.platform.jooq.tables.references.DEPOSIT_MOVEMENT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.member.MemberSchemaFixture
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.postgresql.util.PSQLException
import org.springframework.boot.test.context.SpringBootTest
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
 * The tables `V127` and `V128` create (#588, #590; the ERD's sections of those issues): each
 * constraint refusal by name and SQLSTATE, and the application role's privileges, through the
 * application's connection.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class DepositAccountSchemaIntegrationTests(
    private val dsl: DSLContext,
) {
    private val journals = JournalSchemaFixture(dsl)
    private val members = MemberSchemaFixture(dsl)

    @Test
    fun `a member has one BOSA account a product and any number of savings accounts`() {
        val books = Books("DEPOSIT-ACCOUNT")
        books.account(BOSA)

        assertRefused("uq_deposit_account_bosa", UNIQUE_VIOLATION) { books.account(BOSA) }
        books.account(FOSA)
        books.account(FOSA) { accountNumber = "S-1" }
        assertRefused("uq_deposit_account_number", UNIQUE_VIOLATION) {
            books.account(FOSA) { accountNumber = "S-1" }
        }
        assertRefused("fk_deposit_account_product", FOREIGN_KEY_VIOLATION) {
            books.account(FOSA) { depositProductId = books.products.getValue(BOSA) }
        }
        val other = Books("DEPOSIT-OTHER")
        assertRefused("fk_deposit_account_member", FOREIGN_KEY_VIOLATION) {
            books.account(FOSA) { memberId = other.member }
        }
        assertRefused("fk_deposit_account_branch", FOREIGN_KEY_VIOLATION) {
            books.account(FOSA) { branchId = other.tenant.branchId }
        }
    }

    @Test
    fun `what an account states is its family's and its status's`() {
        val books = Books("DEPOSIT-DETAILS")
        val refusals: List<Triple<String, String, DepositAccountRecord.() -> Unit>> =
            listOf(
                Triple("family_details", BOSA) { name = "Fees" },
                Triple("family_details", FOSA) { interestRoute = "CASH" },
                Triple("family_details", BOSA) {
                    status = "DORMANT"
                    dormantSince = TODAY
                },
                Triple("interest_route", BOSA) { interestRoute = "BANK" },
                Triple("name", FOSA) { name = " " },
                Triple("beneficiary", FOSA) { beneficiaryNameEnc = "sealed" },
                Triple("target", FOSA) { targetAmount = BigDecimal.TEN },
                Triple("target", FOSA) {
                    targetAmount = BigDecimal.ZERO
                    targetOn = TODAY
                },
                Triple("dormant", FOSA) { status = "DORMANT" },
                Triple("dormant", FOSA) { dormantSince = TODAY },
                Triple("closed", FOSA) { status = "CLOSED" },
                Triple("closed", FOSA) {
                    status = "CLOSED"
                    closedOn = TODAY.minusDays(1)
                },
                Triple("number", FOSA) { accountNumber = "x".repeat(71) },
            )
        refusals.forEach { (suffix, family, change) ->
            assertRefused("chk_deposit_account_$suffix", CHECK_VIOLATION) {
                books.account(family, change)
            }
        }
    }

    @Test
    fun `a movement's sign follows its type, and BOSA money does not leave as savings do`() {
        val books = Books("DEPOSIT-SIGN")
        val savings = books.account(FOSA)
        listOf("CREDIT", "TRANSFER_IN", "INTEREST", "OPENING").forEach { type ->
            assertRefused("chk_deposit_movement_amount", CHECK_VIOLATION) {
                books.movement(savings, FOSA) {
                    move(type, "-1")
                    // Interest says what it takes off the accrued interest, which is right here.
                    if (type == "INTEREST") accruedInterestChange = BigDecimal("-1")
                }
            }
        }
        val leaving =
            listOf("WITHDRAWAL", "TRANSFER_OUT", "CHARGE", "OFFSET", "REFUND", "UNCLAIMED")
        leaving.forEach { type ->
            assertRefused("chk_deposit_movement_amount", CHECK_VIOLATION) {
                books.movement(savings, FOSA) { move(type, "1") }
            }
            books.movement(savings, FOSA) { move(type, "-1") }
        }
        val bosa = books.account(BOSA)
        listOf("WITHDRAWAL", "TRANSFER_OUT", "CHARGE", "UNCLAIMED").forEach { type ->
            assertRefused("chk_deposit_movement_family", CHECK_VIOLATION) {
                books.movement(bosa, BOSA) { move(type, "-1") }
            }
        }
        listOf("OFFSET", "REFUND").forEach { type ->
            books.movement(bosa, BOSA) { move(type, "-1") }
        }
        assertRefused("fk_deposit_movement_account", FOREIGN_KEY_VIOLATION) {
            books.movement(bosa, FOSA)
        }
    }

    @Test
    fun `a reference counts once an account and a movement is reversed once, on its account`() {
        val books = Books("DEPOSIT-REF")
        val account = books.account(FOSA)
        val paid = books.movement(account, FOSA) { sourceReference = "receipt-1" }

        assertRefused("uq_deposit_movement_source", UNIQUE_VIOLATION) {
            books.movement(account, FOSA) { sourceReference = "receipt-1" }
        }
        assertRefused("chk_deposit_movement_source_reference", CHECK_VIOLATION) {
            books.movement(account, FOSA) { sourceReference = " " }
        }
        assertRefused("fk_deposit_movement_journal_entry", FOREIGN_KEY_VIOLATION) {
            books.movement(account, FOSA) { journalEntryId = Books("DEPOSIT-ELSE").journal }
        }
        assertRefused("chk_deposit_movement_reversal", CHECK_VIOLATION) {
            books.movement(account, FOSA) { move("REVERSAL", "-10") }
        }
        assertRefused("chk_deposit_movement_reversal", CHECK_VIOLATION) {
            books.movement(account, FOSA) { reversesMovementId = paid }
        }
        assertRefused("fk_deposit_movement_reverses", FOREIGN_KEY_VIOLATION) {
            books.movement(books.account(FOSA), FOSA) { move("REVERSAL", "-10", paid) }
        }
        books.movement(account, FOSA) { move("REVERSAL", "-10", paid) }
        assertRefused("uq_deposit_movement_reverses", UNIQUE_VIOLATION) {
            books.movement(account, FOSA) { move("REVERSAL", "-10", paid) }
        }
    }

    @Test
    fun `no balance is negative and a plan is a BOSA account's, from a first of a month`() {
        val books = Books("DEPOSIT-BALANCE")
        val savings = books.account(FOSA)
        assertRefused("chk_deposit_balance_ledger_balance", CHECK_VIOLATION) {
            books.balance(savings, "-0.01")
        }
        assertRefused("chk_deposit_balance_accrued_interest", CHECK_VIOLATION) {
            books.balance(savings, "0", accrued = "-0.01")
        }
        books.balance(savings, "0")

        val bosa = books.account(BOSA)
        assertRefused("chk_deposit_contribution_plan_family", CHECK_VIOLATION) {
            books.plan(savings, FOSA)
        }
        assertRefused("chk_deposit_contribution_plan_amount", CHECK_VIOLATION) {
            books.plan(bosa, amount = "-1")
        }
        assertRefused("chk_deposit_contribution_plan_month", CHECK_VIOLATION) {
            books.plan(bosa, from = TODAY.plusDays(1))
        }
        books.plan(bosa)
    }

    @Test
    fun `an account has one pending request, and its decision is whole`() {
        val books = Books("DEPOSIT-REQUEST")
        val account = books.account(FOSA)
        val refusals: List<Pair<String, DepositAccountRequestRecord.() -> Unit>> =
            listOf(
                "kind" to { kind = "CLOSE" },
                "reason" to { requestReason = " " },
                "decision" to { decidedBy = CHECKER },
                "second_actor" to { decided("REJECTED", ASKER, "No") },
                "self_approved" to { decided("APPROVED", ASKER) },
                "self_approved" to {
                    decided("APPROVED", CHECKER)
                    selfApproved = true
                },
                "withdrawn" to { decided("WITHDRAWN", CHECKER) },
                "decision_reason" to { decided("REJECTED", CHECKER) },
                "decision_reason" to { decided("APPROVED", CHECKER, "Yes") },
            )
        refusals.forEach { (suffix, change) ->
            assertRefused("chk_deposit_account_request_$suffix", CHECK_VIOLATION) {
                books.request(account, change)
            }
        }
        books.request(account) {
            decided("APPROVED", ASKER)
            selfApproved = true
        }
        books.request(account)
        assertRefused("uq_deposit_account_request_pending", UNIQUE_VIOLATION) {
            books.request(account)
        }
    }

    @Test
    fun `an obligation holds money once, and a hold ends whole`() {
        val books = Books("DEPOSIT-HOLD")
        val account = books.account(BOSA)
        val refusals: List<Pair<String, DepositHoldRecord.() -> Unit>> =
            listOf(
                "kind" to { holdKind = "WHIM" },
                "amount" to { amount = BigDecimal.ZERO },
                "reference" to { obligationReference = " " },
                "ended" to { status = "RELEASED" },
                "ended" to { endedAt = OffsetDateTime.now() },
            )
        refusals.forEach { (suffix, change) ->
            assertRefused("chk_deposit_hold_$suffix", CHECK_VIOLATION) {
                books.hold(account, change)
            }
        }
        val other = books.account(FOSA)
        books.hold(account)
        assertRefused("uq_deposit_hold_pledge", UNIQUE_VIOLATION) { books.hold(other) }
        books.hold(other) { holdKind = "GUARANTEE_LIEN" }
        books.hold(other) {
            status = "RELEASED"
            endedAt = OffsetDateTime.now()
            endedBy = CHECKER
        }
        listOf(account, other).forEach { books.hold(it) { holdKind = "LEGAL" } }
        assertRefused("uq_deposit_hold_legal", UNIQUE_VIOLATION) {
            books.hold(account) { holdKind = "LEGAL" }
        }
    }

    @Test
    fun `a request about a hold states the order or the hold of its own account`() {
        val books = Books("DEPOSIT-ORDER")
        val account = books.account(FOSA)
        val hold = books.hold(account) { holdKind = "LEGAL" }
        val elsewhere = books.hold(books.account(FOSA)) { holdKind = "LEGAL" }
        val refusals: List<Pair<String, DepositAccountRequestRecord.() -> Unit>> =
            listOf(
                "hold" to { kind = "PLACE_HOLD" },
                "hold" to { kind = "RELEASE_HOLD" },
                "hold" to { depositHoldId = hold },
                "hold" to {
                    order()
                    decided("APPROVED", CHECKER)
                },
                "hold_amount" to {
                    order()
                    holdAmount = BigDecimal.ZERO
                },
                "hold_reference" to {
                    order()
                    holdReference = " "
                },
            )
        refusals.forEach { (suffix, change) ->
            assertRefused("chk_deposit_account_request_$suffix", CHECK_VIOLATION) {
                books.request(account, change)
            }
        }
        assertRefused("fk_deposit_account_request_hold", FOREIGN_KEY_VIOLATION) {
            books.request(account) {
                kind = "RELEASE_HOLD"
                depositHoldId = elsewhere
            }
        }
        books.request(account) {
            order()
            decided("APPROVED", CHECKER)
            depositHoldId = hold
        }
    }

    @Test
    fun `the application role rewrites no movement, plan or owner and deletes nothing`() {
        val books = Books("DEPOSIT-GRANTS")
        val account = books.account(BOSA)
        val movement = books.movement(account, BOSA)
        books.plan(account)

        assertPrivilegeRefused("an update of a movement") {
            dsl
                .update(DEPOSIT_MOVEMENT)
                .set(DEPOSIT_MOVEMENT.AMOUNT, BigDecimal.ONE)
                .where(DEPOSIT_MOVEMENT.ID.eq(movement))
                .execute()
        }
        assertPrivilegeRefused("an update of a plan") {
            dsl
                .update(DEPOSIT_CONTRIBUTION_PLAN)
                .set(DEPOSIT_CONTRIBUTION_PLAN.MONTHLY_AMOUNT, BigDecimal.ONE)
                .where(DEPOSIT_CONTRIBUTION_PLAN.DEPOSIT_ACCOUNT_ID.eq(account))
                .execute()
        }
        assertPrivilegeRefused("a change of an account's member") {
            dsl
                .update(DEPOSIT_ACCOUNT)
                .set(DEPOSIT_ACCOUNT.MEMBER_ID, books.member)
                .where(DEPOSIT_ACCOUNT.ID.eq(account))
                .execute()
        }
        listOf(
            DEPOSIT_ACCOUNT,
            DEPOSIT_MOVEMENT,
            DEPOSIT_BALANCE,
            DEPOSIT_CONTRIBUTION_PLAN,
            DEPOSIT_ACCOUNT_REQUEST,
            DEPOSIT_HOLD,
        ).forEach { table ->
            assertPrivilegeRefused("a delete from ${table.name}") {
                dsl.deleteFrom(table).execute()
            }
        }
    }

    private fun DepositMovementRecord.move(
        type: String,
        signed: String,
        reverses: UUID? = null,
    ) {
        movementType = type
        amount = BigDecimal(signed)
        reversesMovementId = reverses
    }

    private fun DepositAccountRequestRecord.order() {
        kind = "PLACE_HOLD"
        holdAmount = BigDecimal.TEN
        holdReference = "Order 1"
    }

    private fun DepositAccountRequestRecord.decided(
        to: String,
        by: UUID,
        reason: String? = null,
    ) {
        status = to
        decidedBy = by
        decidedAt = OffsetDateTime.now()
        decisionReason = reason
    }

    /** One tenant's books with a member, a product of each family and a journal to name. */
    private inner class Books(
        label: String,
    ) {
        val tenant = journals.createTenant(label)
        val organisation: UUID = tenant.organisationId
        val member: UUID =
            members.member(
                organisation,
                tenant.branchId,
                MemberSchemaFixture.Row("M-1", "ACTIVE", admittedOn = TODAY),
            )
        val journal: UUID = journals.insertBalancedJournal(tenant)
        val products =
            mapOf(BOSA to product("DEP", BOSA, "MEMBER_DEPOSIT"), FOSA to product("SAV", FOSA))

        private fun product(
            code: String,
            family: String,
            type: String = "ORDINARY",
        ): UUID {
            val row = dsl.newRecord(DEPOSIT_PRODUCT)
            row.organisationId = organisation
            row.code = code
            row.name = "Product $code"
            row.depositFamily = family
            row.productType = type
            row.currencyCode = "KES"
            row.createdAt = OffsetDateTime.now()
            row.updatedAt = row.createdAt
            row.insert()
            return row.id!!
        }

        fun account(
            family: String,
            change: DepositAccountRecord.() -> Unit = {},
        ): UUID {
            val row = dsl.newRecord(DEPOSIT_ACCOUNT)
            row.organisationId = organisation
            row.memberId = member
            row.depositProductId = products.getValue(family)
            row.depositFamily = family
            row.branchId = tenant.branchId
            row.accountNumber = "$family-${uuidV7()}"
            row.status = "OPEN"
            row.openedOn = TODAY
            row.createdAt = OffsetDateTime.now()
            row.updatedAt = row.createdAt
            row.change()
            row.insert()
            return row.id!!
        }

        fun movement(
            account: UUID,
            family: String,
            change: DepositMovementRecord.() -> Unit = {},
        ): UUID {
            val row = dsl.newRecord(DEPOSIT_MOVEMENT)
            row.organisationId = organisation
            row.depositAccountId = account
            row.depositFamily = family
            row.movementType = "CREDIT"
            row.amount = BigDecimal.TEN
            row.valueDate = TODAY
            row.sourceReference = "receipt-${uuidV7()}"
            row.journalEntryId = journal
            row.createdAt = OffsetDateTime.now()
            row.change()
            row.insert()
            return row.id!!
        }

        fun balance(
            account: UUID,
            amount: String,
            accrued: String = "0",
        ) {
            val row = dsl.newRecord(DEPOSIT_BALANCE)
            row.depositAccountId = account
            row.organisationId = organisation
            row.ledgerBalance = BigDecimal(amount)
            row.accruedInterest = BigDecimal(accrued)
            row.createdAt = OffsetDateTime.now()
            row.updatedAt = row.createdAt
            row.insert()
        }

        fun plan(
            account: UUID,
            family: String = BOSA,
            amount: String = "1000",
            from: LocalDate = TODAY,
        ) {
            val row = dsl.newRecord(DEPOSIT_CONTRIBUTION_PLAN)
            row.organisationId = organisation
            row.depositAccountId = account
            row.depositFamily = family
            row.monthlyAmount = BigDecimal(amount)
            row.effectiveFrom = from
            row.createdAt = OffsetDateTime.now()
            row.insert()
        }

        fun hold(
            account: UUID,
            change: DepositHoldRecord.() -> Unit = {},
        ): UUID {
            val row = dsl.newRecord(DEPOSIT_HOLD)
            row.organisationId = organisation
            row.depositAccountId = account
            row.holdKind = "LOAN_COLLATERAL"
            row.amount = BigDecimal.TEN
            row.obligationReference = "loan-1"
            row.status = "ACTIVE"
            row.createdAt = OffsetDateTime.now()
            row.updatedAt = row.createdAt
            row.change()
            row.insert()
            return row.id!!
        }

        fun request(
            account: UUID,
            change: DepositAccountRequestRecord.() -> Unit = {},
        ) {
            val row = dsl.newRecord(DEPOSIT_ACCOUNT_REQUEST)
            row.organisationId = organisation
            row.depositAccountId = account
            row.kind = "FREEZE"
            row.status = "PENDING"
            row.requestReason = "Court order"
            row.requestedBy = ASKER
            row.requestedAt = OffsetDateTime.now()
            row.selfApproved = false
            row.createdAt = OffsetDateTime.now()
            row.updatedAt = row.createdAt
            row.change()
            row.insert()
        }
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
        const val BOSA = "BOSA"
        const val FOSA = "FOSA"
        val TODAY: LocalDate = LocalDate.of(2099, 1, 1)
        val ASKER: UUID = uuidV7()
        val CHECKER: UUID = uuidV7()
        const val CHECK_VIOLATION = "23514"
        const val UNIQUE_VIOLATION = "23505"
        const val FOREIGN_KEY_VIOLATION = "23503"
    }
}

package com.finaxis.platform.shares.application.account

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.support.AtomicityProbe
import com.finaxis.platform.accounting.support.FinancialTransactionAtomicityFixture
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.JOURNAL_ENTRY
import com.finaxis.platform.jooq.tables.references.JOURNAL_LINE
import com.finaxis.platform.jooq.tables.references.SHARE_ACCOUNT
import com.finaxis.platform.jooq.tables.references.SHARE_BALANCE
import com.finaxis.platform.jooq.tables.references.SHARE_CAPITAL_TOTAL
import com.finaxis.platform.jooq.tables.references.SHARE_MOVEMENT
import com.finaxis.platform.jooq.tables.references.SHARE_OFFSET
import com.finaxis.platform.shares.ShareAccountFixture
import com.finaxis.platform.shares.ShareAccountFixture.Society
import com.finaxis.platform.shares.ShareOffsetDivision
import com.finaxis.platform.shares.ShareOffsetRequest
import com.finaxis.platform.shares.ShareOffsetResult
import com.finaxis.platform.shares.ShareOffsets
import com.finaxis.platform.shares.ShareProductFixture.PackFlags
import com.finaxis.platform.shares.domain.ShareClass
import com.finaxis.platform.shares.domain.ShareOffsetKind
import com.finaxis.platform.shares.domain.SharePermissions
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.IllegalTransactionStateException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Offsets as the lending module makes them, through the port [ShareOffsets] (#558, ADR 0064 S5,
 * S10, S12, S19): what an approval posts and moves, and everything that refuses one.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ShareOffsetServiceIntegrationTests(
    private val dsl: DSLContext,
    private val offsets: ShareOffsets,
    private val transactions: PostingTransactionBoundary,
    private val transactionManager: PlatformTransactionManager,
    database: IsolatedPostgresDatabase,
    context: ApplicationContext,
) {
    private val fixture = ShareAccountFixture(context, dsl, database)

    @Test
    fun `an approval pays each part of the loan, whole or not at all, and once`() {
        val society = society()
        val account = holding(society, "M-0001")
        val (asker, checker) = officer(society) to officer(society)
        val asked = request(society, asker, account)
        assertEquals("1500", paid(account))

        fixture.asOfficer(society, checker, society.branch) {
            atomicity(society).assertRollsBackAtomically(IllegalStateException::class) {
                offsets.approve(society.id, checker, asked, division(society))
                error("injected")
            }
        }
        assertEquals("1500", paid(account))

        val result = approve(society, checker, asked)

        assertEquals(3, result.receipts.size)
        assertEquals("1000", paid(account))
        assertEquals(
            "1000",
            text(dsl.fetchSingle(SHARE_CAPITAL_TOTAL, ownTotal(society)).paidAmount!!),
        )
        assertEquals(
            listOf("fees" to "-50", "interest" to "-150", "principal" to "-300"),
            movements(account, "SEIZURE").map { (reference, amount) ->
                reference.removePrefix("offset:$asked:") to amount
            },
        )
        assertEquals(
            mapOf(
                AccountRole.PRINCIPAL to "300",
                AccountRole.INTEREST_RECEIVABLE to "150",
                AccountRole.FEES_RECEIVABLE to "50",
            ),
            credited(society),
        )
        refused("shares.offset_not_pending") { approve(society, checker, asked) }
        assertNothingTyped(society)
    }

    @Test
    fun `a part of nothing posts nothing and the parts make up the amount`() {
        val society = society()
        val account = holding(society, "M-0001")
        val (asker, checker) = officer(society) to officer(society)
        val asked = request(society, asker, account)

        listOf(
            division(society, principal = "499.99"),
            division(society, principal = "510", interest = "-10"),
            division(society, principal = "499.999", interest = "0.001"),
        ).forEach {
            refused("shares.offset_division_invalid") { approve(society, checker, asked, it) }
        }
        val result = approve(society, checker, asked, division(society, principal = "500"))

        assertEquals(1, result.receipts.size)
        assertEquals(mapOf(AccountRole.PRINCIPAL to "500"), credited(society))
    }

    @Test
    fun `the asker approves only when the tenant lets them, marked as their own approval`() {
        val society = society()
        val account = holding(society, "M-0001")
        val asker = officer(society)
        val asked = request(society, asker, account)

        refused("shares.offset_self_decision") { approve(society, asker, asked) }
        fixture.switchOffsets(society, on = false)
        approve(society, asker, asked)

        assertEquals(true, dsl.fetchSingle(SHARE_OFFSET, SHARE_OFFSET.ID.eq(asked)).selfApproved)
        val audits =
            dsl.fetch(
                AUDIT_EVENT,
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(society.id)
                    .and(AUDIT_EVENT.ACTION.eq("share_offset.approve")),
            )
        assertEquals(setOf("DENIED", "SUCCESS"), audits.map { it.outcome }.toSet())
        val success = audits.single { it.outcome == "SUCCESS" }
        assertEquals("HIGH", success.severity)
        assertContains(success.metadataJsonb.toString(), "selfApproved")
    }

    @Test
    fun `an approval waits until the member's notice has run out`() {
        val society = society(notice = 14)
        val account = holding(society, "M-0001")
        val (asker, checker) = officer(society) to officer(society)
        val early =
            request(society, asker, account) { it.copy(noticeGivenOn = daysAgo(society, 13)) }
        val due = request(society, asker, account) { it.copy(noticeGivenOn = daysAgo(society, 14)) }

        refused("shares.offset_notice_running") { approve(society, checker, early) }
        approve(society, checker, due)

        assertEquals("1000", paid(account))
    }

    @Test
    fun `an approval is refused while the pack states no notice`() {
        val society = society(notice = null)
        val account = holding(society, "M-0001")
        val asked = request(society, officer(society), account)

        refused("regulatory.parameter_missing") { approve(society, officer(society), asked) }
    }

    @Test
    fun `shares are seized only where the terms and the pack let them`() {
        val lawful = society()
        refused("shares.not_seizable") {
            request(lawful, officer(lawful), holding(lawful, "M-0001", lawful.product))
        }
        // The pack forbids the seizure of compulsory shares only.
        val strict = society(seizable = false)
        val voluntary = seizable(strict, "VOL", ShareClass.VOLUNTARY)
        request(strict, officer(strict), holding(strict, "M-0001", voluntary))
    }

    @Test
    fun `shares are netted at exit only for a member who is leaving`() {
        val society = society()
        val member = fixture.member(society, "M-0001")
        fixture.contribute(society, member, "1500")
        val asker = officer(society)
        val netting = { wanted: ShareOffsetRequest ->
            wanted.copy(kind = ShareOffsetKind.EXIT_NETTING)
        }

        refused("shares.offset_member_not_leaving") {
            request(society, asker, accountOf(member), netting)
        }
        fixture.setMemberStatus(member, "EXITING")
        val asked = request(society, asker, accountOf(member), netting)
        approve(society, officer(society), asked)

        assertEquals(3, movements(accountOf(member), "OFFSET").size)
    }

    @Test
    fun `a request states its grounds and takes no more than the account holds`() {
        val society = society()
        val account = holding(society, "M-0001")
        val asker = officer(society)

        listOf<(ShareOffsetRequest) -> ShareOffsetRequest>(
            { it.copy(loanReference = " ") },
            { it.copy(loanReference = "x".repeat(101)) },
            { it.copy(approvingOfficers = emptySet()) },
            { it.copy(noticeGivenOn = daysAgo(society, -1)) },
        ).forEach { change ->
            refused("shares.offset_grounds_invalid") { request(society, asker, account, change) }
        }
        refused("shares.offset_exceeds_balance") {
            request(society, asker, account) { it.copy(amount = BigDecimal("1500.01")) }
        }
        refused("shares.amount_invalid") {
            request(society, asker, account) { it.copy(amount = BigDecimal.ZERO) }
        }
        assertEquals(0, dsl.fetchCount(SHARE_OFFSET, SHARE_OFFSET.SHARE_ACCOUNT_ID.eq(account)))
    }

    @Test
    fun `shares gone since the request are not taken at the approval`() {
        val society = society()
        val account = holding(society, "M-0001")
        val (asker, checker) = officer(society) to officer(society)
        val (first, second) = List(2) { requestOf(society, asker, account, "1000") }

        approve(society, checker, first, division(society, principal = "1000"))

        refused("shares.offset_exceeds_balance") {
            approve(society, checker, second, division(society, principal = "1000"))
        }
        assertEquals("500", paid(account))
    }

    @Test
    fun `a loan of another branch is paid there`() {
        val society = society()
        val account = holding(society, "M-0001")
        val other = fixture.branch(society.id, "TWO")
        fixture.linkBranches(society)
        val asked = request(society, officer(society), account)
        val checker = officer(society, "journal.post_inter_branch")

        approve(society, checker, asked, division(society, principal = "500", branch = other))

        val branches =
            dsl
                .select(JOURNAL_ENTRY.BRANCH_ID)
                .from(JOURNAL_ENTRY)
                .where(JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id))
                .and(JOURNAL_ENTRY.NARRATIVE.startsWith("Share offset"))
                .fetchSet(JOURNAL_ENTRY.BRANCH_ID)
        assertEquals(setOf(society.branch, other), branches)
        assertEquals(1, movements(account, "SEIZURE").size)
    }

    @Test
    fun `the port works only inside the lender's transaction and for who may act`() {
        val society = society()
        val account = holding(society, "M-0001")

        assertThrows<IllegalTransactionStateException> {
            offsets.request(requestFor(society, officer(society), account))
        }
        val poster = fixture.officer(society.id, SharePermissions.MOVEMENT_POST)
        refused("forbidden") { request(society, poster, account) }
        val asked = request(society, officer(society), account)
        refused("forbidden") { approve(society, poster, asked) }
    }

    /** A society whose pack asks [notice] days and lets compulsory shares be [seizable]. */
    private fun society(
        notice: Int? = 0,
        seizable: Boolean = true,
    ) = fixture.society(
        PackFlags(maxOwnership = "100", seizable = seizable, offsetNoticeDays = notice),
    )

    private fun seizable(
        society: Society,
        code: String,
        shareClass: ShareClass = ShareClass.COMPULSORY,
    ): UUID = fixture.product(society.tenant, code, shareClass, seizable = true)

    /** The account of a new member who paid 1500, for a product that may be seized. */
    private fun holding(
        society: Society,
        number: String,
        product: UUID = seizable(society, "SEZ"),
    ): UUID {
        val member = fixture.member(society, number)
        fixture.contribute(society, member, "1500", product = product)
        return accountOf(member)
    }

    private fun accountOf(member: UUID): UUID =
        dsl.fetchSingle(SHARE_ACCOUNT, SHARE_ACCOUNT.MEMBER_ID.eq(member)).id!!

    private fun officer(
        society: Society,
        vararg more: String,
    ): UUID =
        fixture.officer(
            society.id,
            SharePermissions.OFFSET_REQUEST,
            SharePermissions.OFFSET_APPROVE,
            *more,
        )

    private fun daysAgo(
        society: Society,
        days: Long,
    ) = society.tenant.today.minusDays(days)

    private fun requestFor(
        society: Society,
        asker: UUID,
        account: UUID,
    ) = ShareOffsetRequest(
        organisationId = society.id,
        actorId = asker,
        shareAccountId = account,
        kind = ShareOffsetKind.DEFAULT_SEIZURE,
        loanReference = LOAN,
        amount = BigDecimal("500"),
        noticeGivenOn = society.tenant.today,
        approvingOfficers = setOf(asker),
        reason = REASON,
    )

    private fun request(
        society: Society,
        asker: UUID,
        account: UUID,
        change: (ShareOffsetRequest) -> ShareOffsetRequest = { it },
    ): UUID {
        val request = change(requestFor(society, asker, account))
        return fixture.asOfficer(society, asker, society.branch) {
            transactions.execute("share offset test") { offsets.request(request) }
        }
    }

    private fun requestOf(
        society: Society,
        asker: UUID,
        account: UUID,
        amount: String,
    ): UUID = request(society, asker, account) { it.copy(amount = BigDecimal(amount)) }

    private fun approve(
        society: Society,
        checker: UUID,
        offset: UUID,
        division: ShareOffsetDivision = division(society),
    ): ShareOffsetResult =
        fixture.asOfficer(society, checker, society.branch) {
            transactions.execute("share offset test") {
                offsets.approve(society.id, checker, offset, division)
            }
        }

    /** 300, 150 and 50 of a debt; naming the [principal] leaves the rest at nothing. */
    private fun division(
        society: Society,
        principal: String? = null,
        interest: String = if (principal == null) "150" else "0",
        branch: UUID = society.branch,
    ) = ShareOffsetDivision(
        principal = BigDecimal(principal ?: "300"),
        interest = BigDecimal(interest),
        fees = BigDecimal(if (principal == null) "50" else "0"),
        loanBranchId = branch,
    )

    private fun paid(account: UUID): String =
        text(
            dsl.fetchSingle(SHARE_BALANCE, SHARE_BALANCE.SHARE_ACCOUNT_ID.eq(account)).paidAmount!!,
        )

    private fun text(amount: BigDecimal): String = amount.stripTrailingZeros().toPlainString()

    private fun ownTotal(society: Society) = SHARE_CAPITAL_TOTAL.ORGANISATION_ID.eq(society.id)

    /** The source references and amounts of the account's movements of one [type], by reference. */
    private fun movements(
        account: UUID,
        type: String,
    ): List<Pair<String, String>> =
        dsl
            .selectFrom(SHARE_MOVEMENT)
            .where(SHARE_MOVEMENT.SHARE_ACCOUNT_ID.eq(account))
            .and(SHARE_MOVEMENT.MOVEMENT_TYPE.eq(type))
            .orderBy(SHARE_MOVEMENT.SOURCE_REFERENCE)
            .fetch { it.sourceReference!! to text(it.amount!!) }

    /** What the offsets credited to the accounts of the loan's roles. */
    private fun credited(society: Society): Map<AccountRole, String> {
        val roles =
            setOf(
                AccountRole.PRINCIPAL,
                AccountRole.INTEREST_RECEIVABLE,
                AccountRole.FEES_RECEIVABLE,
            )
        val sum = DSL.sum(JOURNAL_LINE.AMOUNT)
        val sums =
            dsl
                .select(JOURNAL_LINE.GL_ACCOUNT_ID, sum)
                .from(JOURNAL_LINE)
                .where(JOURNAL_LINE.ORGANISATION_ID.eq(society.id))
                .and(JOURNAL_LINE.DIRECTION.eq("CREDIT"))
                .groupBy(JOURNAL_LINE.GL_ACCOUNT_ID)
                .fetchMap(JOURNAL_LINE.GL_ACCOUNT_ID, sum)
        return society.tenant.accounts
            .filterKeys { it in roles }
            .mapNotNull { (role, account) -> sums[account]?.let { role to text(it) } }
            .toMap()
    }

    /** No audit row and no journal holds the reason or the loan's reference as typed text. */
    private fun assertNothingTyped(society: Society) {
        val written =
            dsl
                .fetch(AUDIT_EVENT, AUDIT_EVENT.ORGANISATION_ID.eq(society.id))
                .joinToString { "${it.metadataJsonb}" } +
                dsl
                    .fetch(JOURNAL_ENTRY, JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id))
                    .joinToString { "${it.narrative}" }
        assertTrue(REASON !in written && LOAN !in written)
    }

    private fun atomicity(society: Society) =
        FinancialTransactionAtomicityFixture(
            dsl,
            transactionManager,
            listOf(
                AtomicityProbe("journal_entry") {
                    val own = JOURNAL_ENTRY.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(JOURNAL_ENTRY, own).toLong()
                },
                AtomicityProbe("share_movement") {
                    val own = SHARE_MOVEMENT.ORGANISATION_ID.eq(society.id)
                    it.fetchCount(SHARE_MOVEMENT, own).toLong()
                },
                AtomicityProbe("share_offset") {
                    val approved =
                        SHARE_OFFSET.ORGANISATION_ID
                            .eq(society.id)
                            .and(SHARE_OFFSET.STATUS.eq("APPROVED"))
                    it.fetchCount(SHARE_OFFSET, approved).toLong()
                },
                AtomicityProbe("audit_event") {
                    val own =
                        AUDIT_EVENT.ORGANISATION_ID
                            .eq(society.id)
                            .and(AUDIT_EVENT.ACTION.eq("share_offset.approve"))
                    it.fetchCount(AUDIT_EVENT, own).toLong()
                },
            ),
            TransactionDefinition.ISOLATION_SERIALIZABLE,
        )

    private fun refused(
        code: String,
        act: () -> Unit,
    ) = assertEquals(code, assertFailsWith<ApplicationException> { act() }.code)

    private companion object {
        const val LOAN = "LOAN-REF-1"
        const val REASON = "Three months in arrears"
    }
}

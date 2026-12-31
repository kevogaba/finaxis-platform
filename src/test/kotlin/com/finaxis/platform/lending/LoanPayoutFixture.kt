package com.finaxis.platform.lending

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.domain.AccountRole
import com.finaxis.platform.accounting.domain.PostingSide
import com.finaxis.platform.accounting.roleLeg
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.records.LoanChargeRecord
import com.finaxis.platform.jooq.tables.records.LoanProductVersionRecord
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT_VERSION
import com.finaxis.platform.jooq.tables.references.LOAN_PRODUCT_VERSION
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_SIGNATORY
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.member.MemberSchemaFixture
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

/** A society that pays loans out (#610): what [LoanReviewFixture] gives it and open books. */
internal class LoanPayoutFixture(
    context: ApplicationContext,
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    private val api: LendingApi,
) {
    val reviews = LoanReviewFixture(context, dsl, database, api)
    val accounts = LoanAccountFixture(context, dsl, database)
    private val products get() = reviews.offices.products

    /** An approved loan and who approved it last. */
    data class Offered(
        val id: UUID,
        val member: UUID,
        val approver: UUID,
    )

    /** An office with open books; all it is told is told to [LoanReviewFixture]. */
    fun office(
        bylaws: Map<String, Any> = emptyMap(),
        law: Map<String, String> = emptyMap(),
        change: LoanProductVersionRecord.() -> Unit = {},
    ): Office =
        reviews
            .office(
                bylaws = bylaws,
                law = law,
                change = change,
            ).also { accounts.openBooks(it.tenant) }

    /** Charges each loan of [at] what [change] says; at first 1 % held back as a fee. */
    fun charge(
        at: Office,
        change: LoanChargeRecord.() -> Unit,
    ) {
        val version =
            dsl.fetchSingle(LOAN_PRODUCT_VERSION, LOAN_PRODUCT_VERSION.ID.eq(at.version))
        LoanProductRows(dsl).charge(version, change)
    }

    /** An application of [member] over 50,000 that the board approved. */
    fun offered(
        at: Office,
        member: UUID = reviews.offices.lending.member(at.tenant),
        changes: Map<String, Any?> = emptyMap(),
        approver: UUID = reviews.officer(at, LendingPermissions.LOAN_BOARD_APPROVE),
        about: Map<String, Any?> = emptyMap(),
    ): Offered {
        val id = reviews.handedIn(at, changes, member, about)
        reviews.appraise(at, id)
        val approved = reviews.decide(at, id, approver, "APPROVE").expect(200)
        check(approved.text("status") == "OFFERED")
        return Offered(id, member, approver)
    }

    /** Records as the captor of [at] that [signedBy] accepted the offer of [id]. */
    fun accept(
        at: Office,
        id: UUID,
        signedBy: List<UUID> = emptyList(),
        version: Long = reviews.version(id),
        content: ByteArray = AGREEMENT,
    ): LendingApi.Answer {
        val signed = signedBy.joinToString("") { "&signed_by=$it" }
        val path = "${LoanReviewFixture.PATH}/$id/acceptance?row_version=$version$signed"
        return api.upload(at.tenant.id, at.captor, path, content)
    }

    /** What [offered] gives, accepted. */
    fun accepted(
        at: Office,
        member: UUID = reviews.offices.lending.member(at.tenant),
        changes: Map<String, Any?> = emptyMap(),
        about: Map<String, Any?> = emptyMap(),
    ): Offered = offered(at, member, changes, about = about).also { accept(at, it.id).expect(200) }

    /** Says that an application is a [kind] of [loan]. */
    fun about(
        kind: String,
        loan: UUID,
    ): Map<String, Any?> = mapOf("kind" to kind, "changes_loan_id" to loan)

    /** Somebody who may pay loans out. */
    fun payer(at: Office): UUID = reviews.officer(at, LendingPermissions.LOAN_DISBURSE)

    /** Pays [id] out as [person], all that is left unless [more] says an amount. */
    fun payOut(
        at: Office,
        id: UUID,
        person: UUID,
        channel: String = "BANK",
        more: Map<String, Any?> = emptyMap(),
    ): LendingApi.Answer {
        val body = mapOf("row_version" to reviews.version(id), "channel" to channel) + more
        return api.post(at.tenant.id, person, "${LoanReviewFixture.PATH}/$id/payouts", body)
    }

    /** A group that any two of [signatories] sign for. */
    fun group(
        at: Office,
        signatories: List<UUID>,
    ): UUID {
        val group =
            MemberSchemaFixture(dsl).member(
                at.tenant.id,
                at.tenant.branch,
                MemberSchemaFixture.Row("G-${uuidV7()}", type = "GROUP"),
            )
        dsl
            .update(MEMBER)
            .set(MEMBER.MANDATE_RULE, "ANY_TWO")
            .where(MEMBER.ID.eq(group))
            .execute()
        val now = OffsetDateTime.now()
        signatories.forEach { signatory ->
            dsl.newRecord(MEMBER_SIGNATORY).apply {
                organisationId = at.tenant.id
                memberId = group
                signatoryMemberId = signatory
                role = "Official"
                createdAt = now
                updatedAt = now
                insert()
            }
        }
        return group
    }

    /**
     * An open ordinary savings account of [member], whose product takes a loan from the account
     * that the loan credits, or with [elsewhere] from another one.
     */
    fun savings(
        at: Office,
        member: UUID,
        elsewhere: Boolean = false,
    ): UUID {
        val society = at.society
        val control = products.savingsAccount(society)
        val payable =
            if (elsewhere) {
                products.account(society, "2011", "LIABILITY")
            } else {
                society.accounts.getValue(AccountRole.MEMBER_PAYABLE)
            }
        val fees =
            if (elsewhere) {
                products.account(society, "1121", "ASSET")
            } else {
                society.accounts.getValue(AccountRole.FEES_RECEIVABLE)
            }
        val set =
            products.mappingSet(
                society,
                society.accounts +
                    mapOf(
                        AccountRole.SAVINGS_DEPOSITS to control,
                        AccountRole.MEMBER_PAYABLE to payable,
                        AccountRole.FEES_RECEIVABLE to fees,
                    ),
            )
        products.approveRule(
            society,
            "LOAN_TO_SAVINGS",
            listOf(
                roleLeg(1, PostingSide.DEBIT, AccountRole.MEMBER_PAYABLE)
                    .copy(amountSource = "DEPOSIT_OUT"),
                roleLeg(2, PostingSide.CREDIT, AccountRole.SAVINGS_DEPOSITS)
                    .copy(amountSource = "DEPOSIT_IN"),
            ),
        )
        return account(at, member, savingsProduct(at, set))
    }

    private fun savingsProduct(
        at: Office,
        set: UUID,
    ): UUID {
        val now = OffsetDateTime.now()
        val product =
            dsl
                .newRecord(DEPOSIT_PRODUCT)
                .apply {
                    organisationId = at.tenant.id
                    code = "SAV"
                    name = "Savings"
                    depositFamily = "FOSA"
                    productType = "ORDINARY"
                    currencyCode = "KES"
                    createdAt = now
                    updatedAt = now
                    insert()
                }.id!!
        dsl.newRecord(DEPOSIT_PRODUCT_VERSION).apply {
            organisationId = at.tenant.id
            depositProductId = product
            depositFamily = "FOSA"
            productType = "ORDINARY"
            versionNumber = 1
            status = "APPROVED"
            dayCount = "ACTUAL_365"
            interestPayment = "NONE"
            minimumInterestBalance = BigDecimal.ZERO
            minimumBalance = BigDecimal.ZERO
            dormancyMonths = DORMANT_AFTER
            mappingSetId = set
            effectiveFrom = at.tenant.today
            proposedBy = at.tenant.maker
            proposedAt = now
            decidedBy = at.tenant.checker
            decidedAt = now
            createdAt = now
            updatedAt = now
            insert()
        }
        return product
    }

    private fun account(
        at: Office,
        member: UUID,
        product: UUID,
    ): UUID {
        val now = OffsetDateTime.now()
        val account =
            dsl
                .newRecord(DEPOSIT_ACCOUNT)
                .apply {
                    organisationId = at.tenant.id
                    memberId = member
                    depositProductId = product
                    depositFamily = "FOSA"
                    branchId = at.tenant.branch
                    accountNumber = "S-$member"
                    status = "OPEN"
                    openedOn = at.tenant.today
                    createdAt = now
                    updatedAt = now
                    insert()
                }.id!!
        dsl.newRecord(DEPOSIT_BALANCE).apply {
            depositAccountId = account
            organisationId = at.tenant.id
            ledgerBalance = BigDecimal.ZERO
            accruedInterest = BigDecimal.ZERO
            createdAt = now
            updatedAt = now
            insert()
        }
        return account
    }

    companion object {
        /** A signed agreement. */
        val AGREEMENT = "%PDF-1.7 the signed agreement".toByteArray()
        private const val DORMANT_AFTER = 12

        /** The one branch of each tenant, which its people have selected. */
        fun branchOf(dsl: DSLContext): (UUID) -> UUID? =
            { tenant ->
                dsl
                    .select(BRANCH.ID)
                    .from(BRANCH)
                    .where(BRANCH.ORGANISATION_ID.eq(tenant))
                    .fetchOne()
                    ?.value1()
            }
    }
}

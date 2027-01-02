package com.finaxis.platform.creditrisk

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.creditrisk.domain.CreditRiskPermissions
import com.finaxis.platform.jooq.tables.references.DEPOSIT_ACCOUNT
import com.finaxis.platform.jooq.tables.references.DEPOSIT_BALANCE
import com.finaxis.platform.jooq.tables.references.DEPOSIT_HOLD
import com.finaxis.platform.jooq.tables.references.DEPOSIT_PRODUCT
import com.finaxis.platform.jooq.tables.references.GUARANTEE
import com.finaxis.platform.jooq.tables.references.MEMBER_ACKNOWLEDGEMENT
import com.finaxis.platform.lending.LendingApi
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.LoanPayoutFixture
import com.finaxis.platform.lending.LoanReviewFixture
import com.finaxis.platform.lending.asApiDate
import com.finaxis.platform.lending.depositAccount
import com.finaxis.platform.lending.depositOf
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.id
import com.finaxis.platform.member.domain.MemberPermissions
import org.jooq.DSLContext
import org.jooq.JSONB
import org.springframework.context.ApplicationContext
import org.springframework.test.web.servlet.MockMvc
import java.math.BigDecimal
import java.util.UUID

/** A society whose loans need guarantors for all of their principal (#625). */
internal class GuaranteeFixture(
    context: ApplicationContext,
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    mockMvc: MockMvc,
) {
    val api =
        LendingApi(
            mockMvc,
            context.getBean(ApiJsonCodec::class.java),
            AUTHORITIES,
            LoanPayoutFixture.branchOf(dsl),
        )
    val loans = LoanPayoutFixture(context, dsl, database, api)
    private val reviews get() = loans.reviews

    /** An office whose captor of loans also asks for guarantors, and who holds their forms. */
    fun office(): Office =
        loans.office {
            route = arrayOf("APPRAISAL", "SECURITY_CONFIRMATION")
            security = JSONB.valueOf("""[{"kind":"GUARANTORS","cover_percent":"100"}]""")
        }

    /** A member with [amount] in member deposits. */
    fun member(
        at: Office,
        amount: String? = null,
    ): UUID =
        reviews.offices.lending
            .member(at.tenant)
            .also { member -> amount?.let { deposit(at, member, it) } }

    /** Gives [member] an account of [family] that holds [amount]. */
    fun deposit(
        at: Office,
        member: UUID,
        amount: String,
        family: String = "BOSA",
    ): UUID {
        val product =
            dsl.fetchOne(
                DEPOSIT_PRODUCT,
                DEPOSIT_PRODUCT.ORGANISATION_ID.eq(at.tenant.id),
                DEPOSIT_PRODUCT.CODE.eq(family),
            )
        return product?.let { dsl.depositAccount(at, member, it.id!!, BigDecimal(amount)) }
            ?: dsl.depositOf(at, member, family, amount)
    }

    /** Makes [amount] what every account of [member] holds. */
    fun hold(
        member: UUID,
        amount: String,
    ) {
        dsl
            .update(DEPOSIT_BALANCE)
            .set(DEPOSIT_BALANCE.LEDGER_BALANCE, BigDecimal(amount))
            .from(DEPOSIT_ACCOUNT)
            .where(DEPOSIT_ACCOUNT.ID.eq(DEPOSIT_BALANCE.DEPOSIT_ACCOUNT_ID))
            .and(DEPOSIT_ACCOUNT.MEMBER_ID.eq(member))
            .execute()
    }

    /** Somebody who may do [codes]; all acts on guarantees when none is named. */
    fun officer(
        at: Office,
        vararg codes: String = GUARANTEE_CODES,
    ): UUID = reviews.offices.lending.officer(at.tenant.id, *codes)

    /** An application over 50,000 whose appraisal is confirmed. */
    fun application(
        at: Office,
        borrower: UUID = member(at),
    ): UUID = reviews.handedIn(at, member = borrower).also { reviews.appraise(at, it) }

    /** Asks [guarantor] to stand for [application] with [amount]. */
    fun ask(
        at: Office,
        person: UUID,
        application: UUID,
        guarantor: UUID,
        amount: String,
    ): LendingApi.Answer =
        api.post(
            at.tenant.id,
            person,
            "${LoanReviewFixture.PATH}/$application/guarantees",
            mapOf("guarantor_member_id" to guarantor, "amount" to amount),
        )

    /** Does [act] to the guarantee [id]. */
    fun act(
        at: Office,
        person: UUID,
        id: UUID,
        act: String,
        body: Map<String, Any?>? = null,
    ): LendingApi.Answer = api.post(at.tenant.id, person, "${ApiPaths.GUARANTEES}/$id/$act", body)

    /** Uploads and confirms the form the guarantor of [guarantee] signed, unless refused. */
    fun agree(
        at: Office,
        guarantee: UUID,
    ): LendingApi.Answer {
        val row = dsl.fetchSingle(GUARANTEE, GUARANTEE.ID.eq(guarantee))
        val question = row.memberAcknowledgementId!!
        val path =
            "${ApiPaths.MEMBERS}/${row.guarantorMemberId}/acknowledgements/$question/signed-form"
        val staff = officer(at, MemberPermissions.CAPTURE)
        val form = "%PDF-1.7 signed".toByteArray()
        val uploaded =
            api.upload(at.tenant.id, staff, "$path?row_version=${version(question)}", form)
        if (uploaded.status != OK) return uploaded
        return api.post(
            at.tenant.id,
            officer(at, MemberPermissions.APPROVE),
            "$path/confirm",
            mapOf("row_version" to version(question)),
        )
    }

    /** A guarantee that [guarantor] agreed to. */
    fun agreed(
        at: Office,
        application: UUID,
        guarantor: UUID,
        amount: String,
    ): UUID {
        val id =
            ask(at, officer(at), application, guarantor, amount).expect(CREATED).id()
        agree(at, id).expect(200)
        return id
    }

    /** Confirms the security of [id]. */
    fun confirm(
        at: Office,
        id: UUID,
    ): LendingApi.Answer {
        val officer = reviews.officer(at, LendingPermissions.LOAN_APPRAISE)
        return reviews.decide(at, id, officer, "CONFIRM")
    }

    /** Confirms the security of [id] and has the board approve it. */
    fun offer(
        at: Office,
        id: UUID,
    ) {
        confirm(at, id).expect(200)
        val board = reviews.officer(at, LendingPermissions.LOAN_BOARD_APPROVE)
        reviews.decide(at, id, board, "APPROVE").expect(200)
    }

    /** An accepted loan of 50,000 that [guarantor] stands for, and the guarantee. */
    fun accepted(
        at: Office,
        guarantor: UUID,
        borrower: UUID = member(at),
    ): Pair<UUID, UUID> {
        val application = application(at, borrower)
        val guarantee = agreed(at, application, guarantor, "50000")
        offer(at, application)
        loans.accept(at, application).expect(200)
        return application to guarantee
    }

    /** Enters [login] in the register as that of [member], who works for the society. */
    fun insider(
        at: Office,
        member: UUID,
        login: UUID,
    ) {
        val body =
            mapOf(
                "member_id" to member,
                "capacity" to "EMPLOYEE",
                "user_account_id" to login,
                "effective_from" to at.tenant.today.asApiDate(),
            )
        val path = ApiPaths.LOAN_INSIDERS
        val entry =
            api.post(at.tenant.id, at.tenant.maker, path, body).expect(CREATED).id()
        api.post(at.tenant.id, at.tenant.checker, "$path/$entry/approve").expect(200)
    }

    /** What guarantees hold of the money of [member] now. */
    fun held(member: UUID): BigDecimal =
        dsl
            .select(DEPOSIT_HOLD.AMOUNT)
            .from(DEPOSIT_HOLD)
            .join(DEPOSIT_ACCOUNT)
            .on(DEPOSIT_ACCOUNT.ID.eq(DEPOSIT_HOLD.DEPOSIT_ACCOUNT_ID))
            .where(DEPOSIT_ACCOUNT.MEMBER_ID.eq(member))
            .and(DEPOSIT_HOLD.STATUS.eq("ACTIVE"))
            .and(DEPOSIT_HOLD.HOLD_KIND.eq("GUARANTEE_LIEN"))
            .fetch { it.value1()!! }
            .fold(BigDecimal.ZERO, BigDecimal::add)
            .stripTrailingZeros()

    /** The state of the guarantee [id]. */
    fun status(id: UUID): String = dsl.fetchSingle(GUARANTEE, GUARANTEE.ID.eq(id)).status!!

    private fun version(question: UUID): Long =
        dsl
            .fetchSingle(MEMBER_ACKNOWLEDGEMENT, MEMBER_ACKNOWLEDGEMENT.ID.eq(question))
            .rowVersion!!

    companion object {
        private const val OK = 200
        private const val CREATED = 201

        /** Every act on guarantees. */
        val GUARANTEE_CODES =
            arrayOf(
                CreditRiskPermissions.GUARANTEE_CAPTURE,
                CreditRiskPermissions.GUARANTEE_APPROVE,
            )

        private val AUTHORITIES =
            setOf(
                LendingPermissions.APPLICATION_CAPTURE,
                LendingPermissions.LOAN_DISBURSE,
                LendingPermissions.LOAN_VIEW,
                LendingPermissions.INSIDER_PROPOSE,
                LendingPermissions.INSIDER_APPROVE,
                MemberPermissions.CAPTURE,
                MemberPermissions.APPROVE,
            ) + GUARANTEE_CODES
    }
}

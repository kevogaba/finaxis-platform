package com.finaxis.platform.lending

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.authority.AuthorityOperationClass
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.domain.AuthoritySubjectType
import com.finaxis.platform.iam.support.AuthorityLimitRows
import com.finaxis.platform.iam.support.LimitRow
import com.finaxis.platform.jooq.tables.records.LoanProductVersionRecord
import com.finaxis.platform.jooq.tables.references.LOAN_APPLICATION
import com.finaxis.platform.lending.LendingFixture.Tenant
import com.finaxis.platform.lending.LoanApplicationFixture.Companion.ANSWERS
import com.finaxis.platform.lending.LoanApplicationFixture.Office
import com.finaxis.platform.lending.application.capital.CoreCapitalService
import com.finaxis.platform.lending.application.capital.CoreCapitalTerms
import com.finaxis.platform.lending.application.query.LendingActor
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lending.domain.PolicyStage
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.math.BigDecimal
import java.util.UUID

/**
 * A society that decides on loan applications (#608): what [LoanApplicationFixture] gives it,
 * by-laws in force, an approved figure of its core capital and officers for each kind of stage.
 */
internal class LoanReviewFixture(
    private val context: ApplicationContext,
    private val dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    private val api: LendingApi,
) {
    val offices = LoanApplicationFixture(context, dsl, database)
    private val limits = AuthorityLimitRows(dsl)

    /** An office with a core capital of [capital] and by-laws that also say [bylaws]. */
    fun office(
        stages: List<PolicyStage> = listOf(LoanProductFixture.BOARD),
        capital: String = "10000000",
        bylaws: Map<String, Any> = emptyMap(),
        law: Map<String, String> = emptyMap(),
        change: LoanProductVersionRecord.() -> Unit = {},
    ): Office {
        val at = offices.office(stages, law, change)
        offices.products.approveBylaws(at.tenant, bylaws)
        coreCapital(at.tenant, capital)
        return at
    }

    /** Approves [amount] as the core capital of today. */
    fun coreCapital(
        tenant: Tenant,
        amount: String,
    ) {
        val figures = context.getBean(CoreCapitalService::class.java)
        withRequestContext {
            val terms = CoreCapitalTerms(tenant.today, BigDecimal(amount), "Audited accounts")
            val id = figures.propose(LendingActor(tenant.maker, tenant.id), terms).id
            figures.approve(LendingActor(tenant.checker, tenant.id), id)
        }
    }

    /** Somebody who holds [permission], and what it implies, for the whole society. */
    fun officer(
        at: Office,
        permission: String,
    ): UUID = offices.lending.officer(at.tenant.id, permission, LendingPermissions.LOAN_VIEW)

    /** An approver who may approve up to [amount]. */
    fun approver(
        at: Office,
        amount: String,
    ): UUID =
        limited(
            at,
            amount,
            AuthorityOperationClass.LOAN_APPROVE,
            LendingPermissions.LOAN_APPROVE,
        )

    /** Somebody who holds [permissions] and may do acts of [operation] up to [amount]. */
    fun limited(
        at: Office,
        amount: String,
        operation: AuthorityOperationClass,
        vararg permissions: String,
    ): UUID {
        val codes = permissions.toList() + LendingPermissions.LOAN_VIEW
        val person = offices.lending.officer(at.tenant.id, *codes.toTypedArray())
        limits.approved(
            LimitRow(
                organisation = at.tenant.id,
                subject = person,
                operationClass = operation,
                amount = amount,
                from = at.tenant.today.minusDays(1),
                proposedBy = at.tenant.maker,
                decidedBy = at.tenant.checker,
                subjectType = AuthoritySubjectType.USER,
            ),
        )
        return person
    }

    /**
     * An application of [member] that was handed in, with [changes] to a complete one; [about]
     * says which loan it changes and how.
     */
    fun handedIn(
        at: Office,
        changes: Map<String, Any?> = emptyMap(),
        member: UUID = offices.lending.member(at.tenant),
        about: Map<String, Any?> = emptyMap(),
    ): UUID {
        val body =
            mapOf(
                "member_id" to member,
                "loan_product_id" to at.product,
                "answers" to ANSWERS + changes,
            ) + about
        val id =
            api
                .post(at.tenant.id, at.captor, PATH, body)
                .expect(201)
                .id()
        submit(at, id).expect(200)
        return id
    }

    /** Hands the draft [id] in. */
    fun submit(
        at: Office,
        id: UUID,
    ) = api.post(
        at.tenant.id,
        at.captor,
        "$PATH/$id/submit",
        mapOf("row_version" to version(id)),
    )

    /** Decides on [id] as [person], who says [outcome] and [more]. */
    fun decide(
        at: Office,
        id: UUID,
        person: UUID,
        outcome: String,
        more: Map<String, Any?> = emptyMap(),
    ) = api.post(
        at.tenant.id,
        person,
        "$PATH/$id/decisions",
        mapOf(
            "row_version" to version(id),
            "outcome" to outcome,
            "no_interest_declared" to true,
        ) + more,
    )

    /** Confirms the appraisal of [id] as somebody new, and returns them. */
    fun appraise(
        at: Office,
        id: UUID,
    ): UUID {
        val person = officer(at, LendingPermissions.LOAN_APPRAISE)
        decide(at, id, person, "CONFIRM").expect(200)
        return person
    }

    /** `GET` a route under [id] as [person]. */
    fun read(
        at: Office,
        id: UUID,
        path: String = "",
        person: UUID = at.captor,
    ) = api.get(at.tenant.id, person, "$PATH/$id$path")

    /** The stages of [id], each with its state. */
    fun stages(
        at: Office,
        id: UUID,
    ): List<String> =
        read(at, id)
            .expect(200)
            .required("stages")
            .values()
            .map { "${it.text("stage_type")} ${it.text("status")}" }

    /** The version of [id] now. */
    fun version(id: UUID): Long =
        dsl
            .select(LOAN_APPLICATION.ROW_VERSION)
            .from(LOAN_APPLICATION)
            .where(LOAN_APPLICATION.ID.eq(id))
            .fetchSingle()
            .value1()!!

    companion object {
        /** The route of the applications. */
        const val PATH = ApiPaths.LOAN_APPLICATIONS
    }
}

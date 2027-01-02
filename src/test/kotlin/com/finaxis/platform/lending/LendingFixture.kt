package com.finaxis.platform.lending

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.lending.domain.LendingPermissions
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.OrganisationSettingsStore
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.MemberSchemaFixture
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.query.RegulatoryQueryTestSupport
import com.finaxis.platform.regulatory.bindings.RegulatoryBindingTestSupport
import org.jooq.DSLContext
import org.springframework.context.ApplicationContext
import java.time.LocalDate
import java.util.UUID

/**
 * What a lending test needs of a tenant (#606): a pack of its own, two officers and members. The
 * market and years are reserved for tests.
 */
internal class LendingFixture(
    private val context: ApplicationContext,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
) {
    private val tenants =
        TenantAdminOrganisationFixture(
            context.getBean(OrganisationProvisioningService::class.java),
            dsl,
        )
    private val packs =
        RegulatoryQueryTestSupport(
            database.ownerDsl,
            context.getBean(PackVersionProposalService::class.java),
            context.getBean(PackVersionDecisionService::class.java),
        )
    private val bindings = RegulatoryBindingTestSupport(dsl, database.ownerDsl)
    private val members = MemberSchemaFixture(dsl)

    /** A tenant whose [maker] and [checker] hold every code of the lending set-up. */
    data class Tenant(
        val id: UUID,
        val branch: UUID,
        val maker: UUID,
        val checker: UUID,
    ) {
        val today: LocalDate = BUSINESS_DATE
    }

    /**
     * A tenant bound to a pack that says [committeeRequired], or with null nothing of it, and what
     * [law] says; its officers also hold the codes [more].
     */
    fun tenant(
        committeeRequired: Boolean? = false,
        law: Map<String, String> = emptyMap(),
        more: List<String> = emptyList(),
    ): Tenant {
        val stated =
            law + listOfNotNull(committeeRequired?.let { COMMITTEE_KEY to "$it" })
        val pack = packs.freshPack(MARKET)
        packs.approved(
            tenants.createPlatformOperator("lending-pack-maker"),
            tenants.createPlatformOperator("lending-pack-checker"),
            pack,
            FROM,
            packs.parametersOf(pack).filterNot { it.parameterKey in LOAN_KEYS } +
                stated.map { (key, value) -> ProposedParameter(key, null, value, CITATION) },
        )
        val id = bindings.insertOrganisation(market = MARKET, status = "ACTIVE")
        bindings.insertBusinessDate(id, BUSINESS_DATE)
        bindings.insertBinding(id, pack.id, "ACTIVE", effectiveFrom = FROM)
        return Tenant(
            id = id,
            branch = members.branch(id),
            maker = officer(id, *SET_UP, *more.toTypedArray()),
            checker = officer(id, *SET_UP, *more.toTypedArray()),
        )
    }

    /** A person of the tenant's staff who holds [codes], and the views they imply. */
    fun officer(
        organisation: UUID,
        vararg codes: String,
    ): UUID {
        val person = outsider()
        withRequestContext {
            tenants.grantTenantPermissionsWithViews(organisation, person, *codes)
        }
        return person
    }

    /** A person with a login and no access to any tenant. */
    fun outsider(): UUID = packs.bareUser("lending-officer")

    /** An admitted member of the tenant, or with no [number] a draft. */
    fun member(
        tenant: Tenant,
        number: String? = "M-${uuidV7()}",
    ): UUID = members.member(tenant.id, tenant.branch, MemberSchemaFixture.Row(number))

    /** Turns the tenant's switch [key] off, as an approved request of ADR 0066 leaves it. */
    fun switchOff(
        tenant: Tenant,
        key: String,
    ) = switch(tenant, key, on = false)

    /** Stores that [tenant] wants a second person for what [key] says. */
    fun switchOn(
        tenant: Tenant,
        key: String,
    ) = switch(tenant, key, on = true)

    private fun switch(
        tenant: Tenant,
        key: String,
        on: Boolean,
    ) {
        context
            .getBean(OrganisationSettingsStore::class.java)
            .upsertSetting(tenant.id, key, "$on", "BOOLEAN", false, tenant.maker)
    }

    companion object {
        /** The market of every pack and tenant of this fixture (never deployed). */
        const val MARKET = "XA"

        /** The start of each tenant's pack version and binding. */
        val FROM: LocalDate = LocalDate.of(2093, 1, 1)

        /** Every tenant's business date. */
        val BUSINESS_DATE: LocalDate = LocalDate.of(2093, 6, 1)

        private const val COMMITTEE_KEY = "loan_committee_required"

        /** What the packs of this fixture say of loans, unless a test says otherwise. */
        val LAW: Map<String, String> =
            mapOf(
                "loan_max_term_months" to "60",
                "loan_prepayment_charge_allowed" to "true",
                "loan_security_rule" to "\"NONE\"",
                "loan_product_needs_authority" to "false",
                "delinquent_interest_capped" to "true",
                "loan_delinquent_after_days" to "30",
                "loan_application_required_fields" to """["PURPOSE","INCOME"]""",
                "loan_decision_days" to "14",
                "loan_refused_while_in_default" to "true",
                "single_borrower_secured_percent" to "\"10\"",
                "single_borrower_other_percent" to "\"5\"",
            )
        private val LOAN_KEYS = LAW.keys + COMMITTEE_KEY
        private const val CITATION = "Act 1 of 2093, s 1"
        private val SET_UP =
            arrayOf(
                LendingPermissions.POLICY_PROPOSE,
                LendingPermissions.POLICY_APPROVE,
                LendingPermissions.INSIDER_PROPOSE,
                LendingPermissions.INSIDER_APPROVE,
                LendingPermissions.CORE_CAPITAL_PROPOSE,
                LendingPermissions.CORE_CAPITAL_APPROVE,
                LendingPermissions.PRODUCT_PROPOSE,
                LendingPermissions.PRODUCT_APPROVE,
            )
    }
}

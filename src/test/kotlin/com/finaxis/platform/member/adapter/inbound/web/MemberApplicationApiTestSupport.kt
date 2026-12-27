package com.finaxis.platform.member.adapter.inbound.web

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.api.ApiJsonCodec
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.common.web.versioning.ApiPaths
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_DOCUMENT
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.ORGANISATION_REGULATORY_BINDING
import com.finaxis.platform.jooq.tables.references.REFERENCE_SEQUENCE
import com.finaxis.platform.lifecycle.TenantMarket
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.application.bylaw.BylawParameterInput
import com.finaxis.platform.member.application.bylaw.BylawPolicyService
import com.finaxis.platform.member.application.bylaw.ProposeBylawCommand
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.MemberPermissions
import com.finaxis.platform.regulatory.TestLicenceClasses
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.application.catalog.RegulatoryParameterCatalog
import com.finaxis.platform.regulatory.application.packs.ApprovePackVersionCommand
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.packs.PackVersionTestSupport
import com.finaxis.platform.regulatory.application.packs.ProposePackVersionCommand
import com.finaxis.platform.regulatory.application.packs.SubmitPackVersionCommand
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import org.jooq.DSLContext
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import tools.jackson.databind.JsonNode
import java.time.LocalDate
import java.util.UUID

/**
 * A tenant whose bound pack states the E2 KYC keys (no published pack does yet), with by-laws, the
 * people of an application, and the requests that take one from capture to approval.
 */
open class MemberApplicationApiTestSupport(
    mockMvc: MockMvc,
    dsl: DSLContext,
    apiJsonCodec: ApiJsonCodec,
    organisationProvisioningService: OrganisationProvisioningService,
) : MemberPrivacyApiTestSupport(mockMvc, dsl, apiJsonCodec, organisationProvisioningService) {
    @Autowired private lateinit var proposals: PackVersionProposalService

    @Autowired private lateinit var decisions: PackVersionDecisionService

    @Autowired private lateinit var bylawService: BylawPolicyService

    @Autowired protected lateinit var database: IsolatedPostgresDatabase

    /** A country's rules, and what a member of it gives. */
    protected data class Rules(
        val market: String,
        val country: TenantMarket,
        val identityDocuments: List<String>,
        val documents: List<String>,
        val phone: String,
        val currency: String,
        val entityDocuments: List<String> = listOf("REGISTRATION_CERTIFICATE", "MANDATE"),
    )

    /** The approved values of ADR 0062 P3, as `publish-member-kyc-keys.md` states them. */
    protected val tanzania =
        Rules(
            market = "TZ",
            country = TenantMarket.TANZANIA,
            identityDocuments = listOf("NATIONAL_ID"),
            documents = listOf("PHOTO", "ID_SCAN", "PROOF_OF_PAYMENT"),
            phone = "+255712000111",
            currency = "TZS",
        )

    protected val kenya =
        Rules(
            market = "KE",
            country = TenantMarket.KENYA,
            identityDocuments = listOf("NATIONAL_ID", "PASSPORT"),
            documents = listOf("PHOTO", "SIGNATURE", "ID_SCAN"),
            phone = "+254712000111",
            currency = "KES",
        )

    /** A tenant ready to take applications, with the people who act on them. */
    protected inner class Society(
        val tenant: Tenant,
        val rules: Rules,
        val branch: UUID,
    ) {
        val maker get() = tenant.maker
        val officer = officer(tenant.id)
        val verifier = holder(MemberPermissions.IDENTITY_VERIFY)
        val approver = holder(MemberPermissions.APPROVE)

        fun holder(vararg codes: String): AppPrincipalAuthenticationToken {
            val user = seedUser("member-holder")
            fixture.grantTenantPermissionsWithViews(tenant.id, user, *codes)
            return token(tenant.id, user, codes.toSet() + MemberPermissions.VIEW)
        }
    }

    @Suppress("LongParameterList") // Named at each call; most take the defaults.
    protected fun society(
        rules: Rules = tanzania,
        fee: String = "0",
        types: List<String> = listOf("INDIVIDUAL", "JOINT", "GROUP", "CORPORATE"),
        kycKeys: Boolean = true,
        refreshMonths: Long? = null,
        minimumShares: String = "0",
    ): Society {
        val admin = fixture.createPlatformOperator("application-admin")
        val organisation =
            withRequestContext {
                fixture.createActiveOrganisation("application", admin, rules.country)
            }
        val user = seedUser("application-maker")
        fixture.grantTenantPermissionsWithViews(organisation, user, MemberPermissions.CAPTURE)
        val tenant = Tenant(organisation, token(organisation, user))
        if (kycKeys) bind(organisation, rules, refreshMonths) else dateOnly(organisation)
        inForce(organisation, rules.currency, fee, types, TODAY, minimumShares)
        return Society(tenant, rules, branch(organisation))
    }

    /**
     * Publishes a pack of [rules], with any by-law [limits], and binds the tenant to it on a date
     * it is in force.
     */
    protected fun bind(
        organisation: UUID,
        rules: Rules,
        refreshMonths: Long? = null,
        limits: List<ProposedParameter> = emptyList(),
    ) {
        val owner = database.ownerDsl
        val licenceClass = TestLicenceClasses.next()
        val pack =
            RegulatorySchemaFixture(owner, owner)
                .insertPackRow(
                    RegulatorySchemaFixture.PackDraft(
                        marketCode = rules.market,
                        regulator = "R543",
                        licenceClass = licenceClass,
                    ),
                )
        val set =
            PackVersionTestSupport.everyClassSet(licenceClass).filterNot {
                it.parameterKey in
                    kyc(rules, refreshMonths).map(ProposedParameter::parameterKey)
            } + kyc(rules, refreshMonths) + limits
        val maker = fixture.createPlatformOperator("pack-maker")
        val checker = fixture.createPlatformOperator("pack-checker")
        val draft =
            withRequestContext {
                proposals.propose(
                    ProposePackVersionCommand(maker, pack, EFFECTIVE, "Applications", set),
                )
            }
        withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, draft.id)) }
        withRequestContext { decisions.approve(ApprovePackVersionCommand(checker, draft.id)) }
        owner
            .update(ORGANISATION)
            .set(ORGANISATION.COUNTRY_CODE, rules.market)
            .where(ORGANISATION.ID.eq(organisation))
            .execute()
        owner
            .update(ORGANISATION_REGULATORY_BINDING)
            .set(ORGANISATION_REGULATORY_BINDING.PACK_ID, pack)
            .where(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID.eq(organisation))
            .execute()
        dateOnly(organisation)
    }

    /** Moves the tenant to [date], leaving it on whatever pack it is bound to. */
    protected fun dateOnly(
        organisation: UUID,
        date: LocalDate = TODAY,
    ) {
        database.ownerDsl
            .update(BUSINESS_DATE)
            .set(BUSINESS_DATE.CURRENT_BUSINESS_DATE, date)
            .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisation))
            .execute()
    }

    private fun kyc(
        rules: Rules,
        refreshMonths: Long?,
    ): List<ProposedParameter> =
        listOfNotNull(
            RegulatoryParameterCatalog.MEMBER_IDENTITY_DOCUMENT to
                json(rules.identityDocuments),
            RegulatoryParameterCatalog.MEMBER_TAX_IDENTIFIER_REQUIRED to "true",
            RegulatoryParameterCatalog.INDIVIDUAL_REQUIRED_DOCUMENTS to json(rules.documents),
            RegulatoryParameterCatalog.ENTITY_REQUIRED_DOCUMENTS to
                json(rules.entityDocuments),
            RegulatoryParameterCatalog.ENTITY_REQUIRED_IDENTIFIERS to
                """["REGISTRATION_NUMBER","TAX_ID"]""",
            refreshMonths?.let {
                RegulatoryParameterCatalog.KYC_REFRESH_MONTHS to it.toString()
            },
        ).map { (key, value) -> ProposedParameter(key, null, value, "owner decision 24-12-2026") }

    private fun json(names: List<String>): String = names.joinToString(",", "[", "]") { "\"$it\"" }

    /** Approves by-laws of [organisation] that start on [from]. */
    @Suppress("LongParameterList") // What the by-laws say, one argument each.
    protected fun inForce(
        organisation: UUID,
        currency: String,
        fee: String,
        types: List<String>,
        from: LocalDate,
        minimumShares: String = "0",
    ) {
        val proposer = seedUser("bylaw-proposer")
        val checker = seedUser("bylaw-checker")
        fixture.grantTenantPermissionsWithViews(
            organisation,
            proposer,
            MemberPermissions.BYLAW_PROPOSE,
        )
        fixture.grantTenantPermissionsWithViews(
            organisation,
            checker,
            MemberPermissions.BYLAW_APPROVE,
        )
        withRequestContext {
            TenantDataScope.within(organisation) {
                val version =
                    bylawService.propose(
                        ProposeBylawCommand(
                            actor = MemberActor(proposer, organisation),
                            effectiveFrom = from,
                            parameters =
                                listOf(
                                    BylawParameterInput(
                                        "entrance_fee",
                                        mapOf("amount" to fee, "currency" to currency),
                                    ),
                                    BylawParameterInput("exit_notice_days", 60),
                                    BylawParameterInput("dormancy_months", 12),
                                    BylawParameterInput("allowed_member_types", types),
                                    BylawParameterInput(
                                        "minimum_share_capital",
                                        mapOf("amount" to minimumShares, "currency" to currency),
                                    ),
                                ),
                        ),
                    )
                bylawService.approve(MemberActor(checker, organisation), version.id)
            }
        }
    }

    protected fun version(member: UUID): Long =
        checkNotNull(dsl.fetchValue(MEMBER.ROW_VERSION, MEMBER.ID.eq(member)))

    protected fun status(member: UUID): String =
        checkNotNull(dsl.fetchValue(MEMBER.STATUS, MEMBER.ID.eq(member)))

    /** A bare individual: nothing but what capture requires. */
    protected fun draft(society: Society): UUID =
        captureId(
            society.maker,
            """{"member_type":"INDIVIDUAL","home_branch_id":"${society.branch}",
                "person":{"first_name":"Zawadi","last_name":"Mollel"}}""",
        )

    protected fun details(
        society: Society,
        member: UUID,
        dateOfBirth: String = "31-01-1990",
    ) {
        amend(
            society.maker,
            "$member",
            """{"row_version":${version(member)},"home_branch_id":"${society.branch}",
                "person":{"first_name":"Zawadi","last_name":"Mollel",
                "date_of_birth":"$dateOfBirth","gender":"FEMALE","marital_status":"SINGLE",
                "occupation":"Farmer"},"addresses":[{"address_type":"PHYSICAL",
                "line1":"Plot 17","locality":"Moshi","country_code":"KE"}]}""",
        ).expect(200)
    }

    protected fun identifiers(
        society: Society,
        member: UUID,
        vararg values: Pair<String, String>,
    ) {
        val stated =
            values.joinToString(",") { (type, value) ->
                """{"identifier_type":"$type","value":"$value"}"""
            }
        amend(
            society.maker,
            "$member/identifiers",
            """{"row_version":${version(member)},"identifiers":[$stated]}""",
        ).expect(200)
    }

    protected fun nextOfKin(
        society: Society,
        member: UUID,
    ) {
        amend(
            society.maker,
            "$member/related-parties",
            """{"row_version":${version(member)},"related_parties":[
                {"relation_kind":"NEXT_OF_KIN","full_name":"Neema Kin",
                "relationship":"Sister"}]}""",
        ).expect(200)
    }

    protected fun document(
        society: Society,
        member: UUID,
        type: String,
    ): UUID {
        val path = "${ApiPaths.MEMBERS}/$member/documents/$type"
        mockMvc
            .post("$path?row_version=${version(member)}") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_PDF
                content = "%PDF-1.7 application".toByteArray()
                with(authentication(society.maker))
            }.expect(201)
        // A mutation answers the member; the document is read back.
        return checkNotNull(currentDocumentId(member, type))
    }

    /** The newest current document of [type] that [member] holds. */
    private fun currentDocumentId(
        member: UUID,
        type: String,
    ): UUID? =
        dsl
            .select(MEMBER_DOCUMENT.ID)
            .from(MEMBER_DOCUMENT)
            .where(MEMBER_DOCUMENT.MEMBER_ID.eq(member))
            .and(MEMBER_DOCUMENT.DOCUMENT_TYPE.eq(type))
            .and(MEMBER_DOCUMENT.STATUS.eq("CURRENT"))
            .orderBy(MEMBER_DOCUMENT.ID.desc())
            .limit(1)
            .fetchOne(MEMBER_DOCUMENT.ID)

    protected fun consentToProcessing(
        society: Society,
        member: UUID,
    ) {
        consent(society.officer, member, "PROCESSING", true).expect(201)
    }

    /** An individual with everything [society] asks, and no fee to pay. */
    protected fun complete(
        society: Society,
        nationalId: String = "19900131AB",
        phone: String = society.rules.phone,
    ): UUID {
        val member = draft(society)
        details(society, member)
        val values = mutableListOf("NATIONAL_ID" to nationalId, "PHONE" to phone)
        values += "TAX_ID" to "A$nationalId"
        identifiers(society, member, *values.toTypedArray())
        nextOfKin(society, member)
        society.rules.documents.forEach { document(society, member, it) }
        consentToProcessing(society, member)
        return member
    }

    /** The `SACCO_MEMBER` counter: the number the next admission takes. */
    protected fun nextNumber(society: Society): Long =
        checkNotNull(
            dsl
                .select(REFERENCE_SEQUENCE.NEXT_VALUE)
                .from(REFERENCE_SEQUENCE)
                .where(REFERENCE_SEQUENCE.ORGANISATION_ID.eq(society.tenant.id))
                .and(REFERENCE_SEQUENCE.SEQUENCE_CODE.eq("SACCO_MEMBER"))
                .fetchSingle()
                .value1(),
        )

    /** Approved under by-laws that charge a fee, so with a referenced proof of payment. */
    protected fun approvedWithProof(
        society: Society,
        nationalId: String = "19900131AB",
        phone: String = society.rules.phone,
        reference: String = "MPESA-1",
    ): UUID {
        val member = complete(society, nationalId, phone)
        val proof =
            currentDocumentId(member, "PROOF_OF_PAYMENT")
                ?: document(society, member, "PROOF_OF_PAYMENT")
        mockMvc
            .patch("${ApiPaths.MEMBERS}/$member/documents/$proof") {
                header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                contentType = MediaType.APPLICATION_JSON
                content =
                    """{"row_version":${version(member)},"payment_reference":"$reference"}"""
                with(authentication(society.maker))
            }.expect(200)
        submit(society, member).expect(200)
        verifyAll(society, member, nationalId = nationalId)
        act(society.verifier, member, "complete-verification").expect(200)
        act(society.approver, member, "approve").expect(200)
        return member
    }

    /** The version an act names and its idempotency key. */
    protected data class Attempt(
        val rowVersion: Long,
        val key: UUID = uuidV7(),
    )

    protected fun act(
        token: AppPrincipalAuthenticationToken,
        member: UUID,
        route: String,
        reason: String? = null,
        attempt: Attempt = Attempt(version(member)),
    ): ResultActionsDsl {
        val why = reason?.let { ""","reason":"$it"""" }.orEmpty()
        return mockMvc.post("${ApiPaths.MEMBERS}/$member/$route") {
            header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, attempt.key.toString())
            contentType = MediaType.APPLICATION_JSON
            content = """{"row_version":${attempt.rowVersion}$why}"""
            with(authentication(token))
        }
    }

    protected fun submit(
        society: Society,
        member: UUID,
    ): ResultActionsDsl = act(society.maker, member, "submit")

    /** Verifies every number a document proves, as [token]. */
    protected fun verifyAll(
        society: Society,
        member: UUID,
        token: AppPrincipalAuthenticationToken = society.verifier,
        nationalId: String = "19900131AB",
    ) {
        val proving =
            mapOf(
                "NATIONAL_ID" to (nationalId to "NATIONAL_ID_CARD"),
                "TAX_ID" to ("A$nationalId" to TAX_SEEN),
                "REGISTRATION_NUMBER" to (REGISTRATION to "REGISTRATION_CERTIFICATE"),
            )
        val individual =
            dsl.fetchValue(MEMBER.MEMBER_TYPE, MEMBER.ID.eq(member)) == "INDIVIDUAL"
        val numbers =
            if (individual) proving else proving + ("TAX_ID" to (ENTITY_TAX_ID to TAX_SEEN))
        dsl
            .select(MEMBER_IDENTIFIER.ID, MEMBER_IDENTIFIER.IDENTIFIER_TYPE)
            .from(MEMBER_IDENTIFIER)
            .where(MEMBER_IDENTIFIER.MEMBER_ID.eq(member))
            .and(MEMBER_IDENTIFIER.SUPERSEDED_AT.isNull)
            .fetch()
            .forEach { row ->
                val (number, seen) = numbers[row.value2()] ?: return@forEach
                mockMvc
                    .post(verifications(member, checkNotNull(row.value1()))) {
                        header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
                        contentType = MediaType.APPLICATION_JSON
                        content =
                            """{"row_version":${version(member)},"outcome":"VERIFIED",
                                "document_number":"$number","document_seen":"$seen"}"""
                        with(authentication(token))
                    }.expect(201)
            }
    }

    private fun verifications(
        member: UUID,
        identifier: UUID,
    ): String = "${ApiPaths.MEMBERS}/$member/identifiers/$identifier/verifications"

    /** Submitted, verified and under review. */
    protected fun underReview(
        society: Society,
        nationalId: String = "19900131AB",
        phone: String = society.rules.phone,
    ): UUID {
        val member = complete(society, nationalId, phone)
        submit(society, member).expect(200)
        verifyAll(society, member, nationalId = nationalId)
        act(society.verifier, member, "complete-verification").expect(200)
        return member
    }

    /** Submitted, verified, reviewed and approved. */
    protected fun approved(
        society: Society,
        nationalId: String = "19900131AB",
        phone: String = society.rules.phone,
    ): UUID {
        val member = underReview(society, nationalId, phone)
        act(society.approver, member, "approve").expect(200)
        return member
    }

    protected fun liveIdentifiers(member: UUID): Int =
        dsl.fetchCount(
            MEMBER_IDENTIFIER,
            MEMBER_IDENTIFIER.MEMBER_ID.eq(member).and(MEMBER_IDENTIFIER.IS_LIVE.isTrue),
        )

    protected fun denials(
        society: Society,
        action: String,
    ): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ORGANISATION_ID
                .eq(society.tenant.id)
                .and(AUDIT_EVENT.ACTION.eq(action))
                .and(AUDIT_EVENT.OUTCOME.eq("DENIED")),
        )

    protected fun read(
        token: AppPrincipalAuthenticationToken,
        path: String,
    ): JsonNode = get(token, "${ApiPaths.MEMBERS}/$path").expect(200)

    protected fun readiness(
        society: Society,
        member: UUID,
    ): List<String> =
        read(society.maker, "$member/readiness")
            .required("requirements")
            .toList()
            .map { it.text("code") }

    protected companion object {
        const val REGISTRATION = "BRN001234"
        const val ENTITY_TAX_ID = "P051234567Z"
        const val TAX_SEEN = "TAX_CERTIFICATE"
        val EFFECTIVE: LocalDate = LocalDate.of(2045, 1, 1)
        val TODAY: LocalDate = LocalDate.of(2045, 1, 16)
    }
}

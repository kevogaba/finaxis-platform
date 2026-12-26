package com.finaxis.platform.segregation

import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.FiscalPeriodCloseRequestService
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.manual.ManualJournalService
import com.finaxis.platform.accounting.application.mapping.AccountMappingSetService
import com.finaxis.platform.accounting.application.opening.OpeningBatchPreparationService
import com.finaxis.platform.accounting.application.rates.ExchangeRateService
import com.finaxis.platform.accounting.application.rates.ExchangeRateToleranceService
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.application.watch.BalanceWatchThresholdService
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.iam.application.authority.AuthorityLimitService
import com.finaxis.platform.jooq.tables.references.EMPLOYER
import com.finaxis.platform.jooq.tables.references.KEYCLOAK_IDENTITY_LINK
import com.finaxis.platform.jooq.tables.references.KYC_REVIEW
import com.finaxis.platform.jooq.tables.references.MEMBER
import com.finaxis.platform.jooq.tables.references.MEMBER_IDENTIFIER
import com.finaxis.platform.jooq.tables.references.MEMBER_STATUS_REQUEST
import com.finaxis.platform.jooq.tables.references.USER_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.TenantMarket
import com.finaxis.platform.lifecycle.application.BranchProvisioningService
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.calendar.BusinessCalendarClosureService
import com.finaxis.platform.lifecycle.application.makerchecker.MakerCheckerSwitchRequestStore
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.member.ConsentPurpose
import com.finaxis.platform.member.MandateRule
import com.finaxis.platform.member.MemberAcknowledgements
import com.finaxis.platform.member.MemberBusinessDateLookup
import com.finaxis.platform.member.MemberType
import com.finaxis.platform.member.adapter.outbound.persistence.JooqIdentityVerificationStore
import com.finaxis.platform.member.application.CaptureMemberCommand
import com.finaxis.platform.member.application.IdentityEvidence
import com.finaxis.platform.member.application.MemberAddress
import com.finaxis.platform.member.application.MemberDetails
import com.finaxis.platform.member.application.MemberDocumentService
import com.finaxis.platform.member.application.MemberDraft
import com.finaxis.platform.member.application.MemberDraftService
import com.finaxis.platform.member.application.MemberEmploymentInput
import com.finaxis.platform.member.application.MemberEmploymentService
import com.finaxis.platform.member.application.MemberIdentifierInput
import com.finaxis.platform.member.application.MemberIdentifierService
import com.finaxis.platform.member.application.MemberPerson
import com.finaxis.platform.member.application.MemberRecord
import com.finaxis.platform.member.application.MemberRelatedPartyService
import com.finaxis.platform.member.application.MemberSignatoryInput
import com.finaxis.platform.member.application.MemberSignatoryService
import com.finaxis.platform.member.application.MemberStore
import com.finaxis.platform.member.application.NewIdentityVerification
import com.finaxis.platform.member.application.NewMember
import com.finaxis.platform.member.application.ReplaceMemberEmploymentsCommand
import com.finaxis.platform.member.application.ReplaceMemberIdentifiersCommand
import com.finaxis.platform.member.application.ReplaceMemberSignatoriesCommand
import com.finaxis.platform.member.application.ReplaceRelatedPartiesCommand
import com.finaxis.platform.member.application.UploadMemberDocumentCommand
import com.finaxis.platform.member.application.UploadedFile
import com.finaxis.platform.member.application.acknowledgement.AcknowledgementDeskService
import com.finaxis.platform.member.application.bylaw.BylawParameterInput
import com.finaxis.platform.member.application.bylaw.BylawPolicyService
import com.finaxis.platform.member.application.bylaw.BylawPolicyVersion
import com.finaxis.platform.member.application.bylaw.ProposeBylawCommand
import com.finaxis.platform.member.application.change.MemberChangeActCommand
import com.finaxis.platform.member.application.change.MemberChangeDocumentService
import com.finaxis.platform.member.application.change.MemberChangeProposal
import com.finaxis.platform.member.application.change.MemberChangeService
import com.finaxis.platform.member.application.change.ProposeMemberChangeCommand
import com.finaxis.platform.member.application.change.UploadChangeDocumentCommand
import com.finaxis.platform.member.application.employer.Employer
import com.finaxis.platform.member.application.employer.EmployerService
import com.finaxis.platform.member.application.employer.RegisterEmployerCommand
import com.finaxis.platform.member.application.imports.MemberImportService
import com.finaxis.platform.member.application.imports.MemberImportStore
import com.finaxis.platform.member.application.privacy.DataSubjectRequestService
import com.finaxis.platform.member.application.privacy.MemberConsentService
import com.finaxis.platform.member.application.privacy.OpenDataSubjectRequestCommand
import com.finaxis.platform.member.application.privacy.RecordConsentCommand
import com.finaxis.platform.member.application.query.MemberActor
import com.finaxis.platform.member.domain.AddressType
import com.finaxis.platform.member.domain.ConsentMethod
import com.finaxis.platform.member.domain.DataSubjectRequestKind
import com.finaxis.platform.member.domain.DocumentSeen
import com.finaxis.platform.member.domain.EmployerStatus
import com.finaxis.platform.member.domain.IdentifierType
import com.finaxis.platform.member.domain.KycReviewStatus
import com.finaxis.platform.member.domain.MemberDocumentType
import com.finaxis.platform.member.domain.MemberStatus
import com.finaxis.platform.member.domain.MemberStatusChangeKind
import com.finaxis.platform.member.domain.MemberStatusRequestStatus
import com.finaxis.platform.member.domain.RelatedParty
import com.finaxis.platform.member.domain.RelationKind
import com.finaxis.platform.member.domain.VerificationOutcome
import com.finaxis.platform.notifications.application.template.NotificationActor
import com.finaxis.platform.notifications.application.template.NotificationTemplate
import com.finaxis.platform.notifications.application.template.NotificationTemplateService
import com.finaxis.platform.notifications.application.template.PutTemplateCommand
import com.finaxis.platform.notifications.application.template.TemplateContent
import com.finaxis.platform.notifications.domain.NotificationChannel
import com.finaxis.platform.notifications.domain.NotificationEvent
import com.finaxis.platform.regulatory.application.policy.IdentityVerificationSource
import org.jooq.DSLContext
import org.jooq.impl.DSL
import org.springframework.context.ApplicationContext
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

private const val MEMBER_NUMBER_LENGTH = 40

/**
 * The application services the seeders call, as the application wires them (#514). A data class,
 * so the seeders take one parameter for all of them; [of] reads them from the context.
 */
data class SeedingServices(
    val acknowledgements: MemberAcknowledgements,
    val acknowledgementDesk: AcknowledgementDeskService,
    val imports: MemberImportService,
    val importStore: MemberImportStore,
    val transactions: TransactionTemplate,
    val organisations: OrganisationProvisioningService,
    val branches: BranchProvisioningService,
    val closures: BusinessCalendarClosureService,
    val switchRequests: MakerCheckerSwitchRequestStore,
    val authorityLimits: AuthorityLimitService,
    val manualJournals: ManualJournalService,
    val engine: PostingEngine,
    val postings: PostingTransactionBoundary,
    val postingRules: PostingRuleService,
    val closeRequests: FiscalPeriodCloseRequestService,
    val exchangeRates: ExchangeRateService,
    val tolerances: ExchangeRateToleranceService,
    val thresholds: BalanceWatchThresholdService,
    val chart: ChartOfAccountsService,
    val mappingSets: AccountMappingSetService,
    val openings: OpeningBatchPreparationService,
    val members: MemberDraftService,
    val identifiers: MemberIdentifierService,
    val relatedParties: MemberRelatedPartyService,
    val employers: EmployerService,
    val consents: MemberConsentService,
    val dataRequests: DataSubjectRequestService,
    val employments: MemberEmploymentService,
    val memberStore: MemberStore,
    val signatories: MemberSignatoryService,
    val bylaws: BylawPolicyService,
    val documents: MemberDocumentService,
    val changes: MemberChangeService,
    val changeDocuments: MemberChangeDocumentService,
    val businessDates: MemberBusinessDateLookup,
    val templates: NotificationTemplateService,
) {
    companion object {
        /** The services of [context]: each is the one bean the application wires. */
        fun of(context: ApplicationContext): SeedingServices =
            SeedingServices(
                acknowledgements = context.getBean(MemberAcknowledgements::class.java),
                acknowledgementDesk =
                    context.getBean(AcknowledgementDeskService::class.java),
                imports = context.getBean(MemberImportService::class.java),
                importStore = context.getBean(MemberImportStore::class.java),
                transactions = context.getBean(TransactionTemplate::class.java),
                organisations = context.getBean(OrganisationProvisioningService::class.java),
                branches = context.getBean(BranchProvisioningService::class.java),
                closures = context.getBean(BusinessCalendarClosureService::class.java),
                switchRequests =
                    context.getBean(MakerCheckerSwitchRequestStore::class.java),
                authorityLimits = context.getBean(AuthorityLimitService::class.java),
                manualJournals = context.getBean(ManualJournalService::class.java),
                engine = context.getBean(PostingEngine::class.java),
                postings = context.getBean(PostingTransactionBoundary::class.java),
                postingRules = context.getBean(PostingRuleService::class.java),
                closeRequests = context.getBean(FiscalPeriodCloseRequestService::class.java),
                exchangeRates = context.getBean(ExchangeRateService::class.java),
                tolerances = context.getBean(ExchangeRateToleranceService::class.java),
                thresholds = context.getBean(BalanceWatchThresholdService::class.java),
                chart = context.getBean(ChartOfAccountsService::class.java),
                mappingSets = context.getBean(AccountMappingSetService::class.java),
                openings = context.getBean(OpeningBatchPreparationService::class.java),
                members = context.getBean(MemberDraftService::class.java),
                identifiers = context.getBean(MemberIdentifierService::class.java),
                relatedParties = context.getBean(MemberRelatedPartyService::class.java),
                employers = context.getBean(EmployerService::class.java),
                consents = context.getBean(MemberConsentService::class.java),
                dataRequests = context.getBean(DataSubjectRequestService::class.java),
                employments = context.getBean(MemberEmploymentService::class.java),
                memberStore = context.getBean(MemberStore::class.java),
                signatories = context.getBean(MemberSignatoryService::class.java),
                bylaws = context.getBean(BylawPolicyService::class.java),
                documents = context.getBean(MemberDocumentService::class.java),
                changes = context.getBean(MemberChangeService::class.java),
                changeDocuments = context.getBean(MemberChangeDocumentService::class.java),
                businessDates = context.getBean(MemberBusinessDateLookup::class.java),
                templates = context.getBean(NotificationTemplateService::class.java),
            )
    }
}

/**
 * Seeds the two tenants the segregation suite probes (#514, decision L): tenant A, the caller, and
 * tenant B, the target. Each is a real `ACTIVE` Kenyan tenant provisioned through the provisioning
 * saga, with its own administrator holding the seeded `TENANT_ADMIN` role, and one row of every
 * lifecycle, IAM and accounting kind ([LifecycleResourceSeeder], [AccountingResourceSeeder]).
 *
 * The pair is seeded once per database and cached, so every segregation class in one context
 * shares it. Planting uses the owner's connection, which the application role may not do (a
 * fixture writes what the application cannot), and every service call is the application's own.
 * Reads of the pair are through the same owner connection.
 *
 * Seeding is not atomic. A failure after tenant A is written leaves A in the database, and the
 * next call seeds a fresh pair beside it; the oracles key on B's ids, so the leftover is harmless.
 * [seededPairs] holds one entry per owner connection, that is one per segregation context in the
 * JVM, so a context that is closed and rebuilt over a new database seeds its own pair.
 */
class SegregationSeeder(
    private val services: SeedingServices,
    database: IsolatedPostgresDatabase,
) {
    private val dsl: DSLContext = database.ownerDsl
    private val fixture = TenantAdminOrganisationFixture(services.organisations, dsl)
    private val lifecycle =
        LifecycleResourceSeeder(
            services.branches,
            services.closures,
            services.switchRequests,
            services.authorityLimits,
            dsl,
        )
    private val accounting = AccountingResourceSeeder(dsl, services)
    private val members = services.members
    private val identifiers = services.identifiers
    private val relatedParties = services.relatedParties
    private val employers = services.employers
    private val consents = services.consents
    private val dataRequests = services.dataRequests
    private val employments = services.employments
    private val memberStore = services.memberStore
    private val changes = services.changes
    private val changeDocuments = services.changeDocuments
    private val signatories = services.signatories
    private val bylaws = services.bylaws
    private val documents = services.documents
    private val businessDates = services.businessDates
    private val templates = services.templates

    /** The seeded pair of this context: seeded on the first call, the same pair after it. */
    fun tenants(): SegregationTenants =
        synchronized(seededPairs) {
            seededPairs.getOrPut(dsl) { seedPair() }
        }

    private fun seedPair(): SegregationTenants =
        SegregationTenants(
            a = seedTenant(MARKER_PREFIX_A),
            b = seedTenant(MARKER_PREFIX_B),
        )

    private fun seedTenant(prefix: String): SegregationTenant {
        val marker = SegregationMarkers.next(prefix)
        val admin = insertAdministrator(marker)
        val organisation =
            withRequestContext {
                fixture.createActiveOrganisation(marker, admin, TenantMarket.KENYA)
            }
        val seeded = lifecycle.seed(organisation, admin, marker)
        // A second person to approve what the administrator proposes (ADR 0061 D2, maker-checker).
        // Only the two approval codes: the checker cannot do anything else the administrator can.
        val checker = insertAdministrator("$marker-checker")
        withRequestContext {
            fixture.grantTenantPermissionsWithViews(
                organisation,
                checker,
                AccountingPermissions.ACCOUNT_MAPPING_APPROVE,
                AccountingPermissions.POSTING_RULE_APPROVE,
            )
        }
        val planted =
            accounting.seed(
                organisation,
                admin,
                checker,
                checkNotNull(seeded.ids[ResourceKind.BRANCH]),
                marker,
            )
        val captured = seedMember(organisation, admin, seeded, marker)
        // Last on this member: an upload moves its version, which the body samples name.
        val (member, memberIds) = seedMemberRows(organisation, admin, captured)
        val employer = seedEmployer(organisation, admin, marker)
        val employed = seedEmployment(organisation, admin, seeded, marker, employer)
        val group = seedGroup(organisation, admin, seeded, member.id, marker)
        val bylaw = seedBylaw(organisation, admin)
        val template = seedTemplate(organisation, admin, marker)
        val dataRequest = seedPrivacy(organisation, admin, member.id)
        val changes = seedChanges(organisation, admin, seeded, marker)
        return SegregationTenant(
            organisationId = organisation,
            adminUserId = admin,
            adminMembershipId = checkNotNull(seeded.ids[ResourceKind.MEMBERSHIP]),
            adminSubject = adminSubjectOf(admin),
            marker = marker,
            ids =
                seeded.ids + planted.ids +
                    // Read again: the rows seeded since would push the older one off the page.
                    (ResourceKind.AUDIT_EVENT to lifecycle.auditEventOf(organisation)) +
                    memberIds +
                    changes.ids +
                    (ResourceKind.EMPLOYER to employer.id) +
                    (ResourceKind.DATA_SUBJECT_REQUEST to dataRequest) +
                    (ResourceKind.EMPLOYED_MEMBER to employed.id) +
                    (ResourceKind.ENTITY_MEMBER to group.id) +
                    (ResourceKind.BYLAW_VERSION to bylaw.id) +
                    (ResourceKind.NOTIFICATION_TEMPLATE to template.id),
            values =
                seeded.values + planted.values +
                    rowVersions(member, employed, group) + changes.values +
                    ("employer_row_version" to employer.rowVersion.toString()) +
                    ("document_type" to MemberDocumentType.ID_SCAN.name) +
                    templateValues(template),
        )
    }

    private data class SeededChanges(
        val ids: Map<ResourceKind, UUID>,
        val values: Map<String, String>,
    )

    /**
     * An admitted member with a pending change and one file proposed with it, and a second with
     * none. Admission needs a second person and a whole application, so the state is set directly.
     */
    private fun seedChanges(
        organisation: UUID,
        admin: UUID,
        seeded: LifecycleResourceSeeder.Seeded,
        marker: String,
    ): SeededChanges {
        val changed = admit(seedMember(organisation, admin, seeded, marker), "$marker-C")
        val admitted = admit(seedMember(organisation, admin, seeded, marker), "$marker-A")
        val actor = MemberActor(admin, organisation)
        val attached =
            TenantDataScope.within(organisation) {
                val change =
                    changes.propose(
                        ProposeMemberChangeCommand(
                            actor,
                            changed.id,
                            changed.rowVersion,
                            MemberChangeProposal(
                                addresses =
                                    listOf(
                                        MemberAddress(
                                            type = AddressType.PHYSICAL,
                                            line1 = "$marker lane",
                                            line2 = null,
                                            locality = null,
                                            region = null,
                                            postalCode = null,
                                            countryCode = "KE",
                                        ),
                                    ),
                                documents = true,
                            ),
                        ),
                    )
                changeDocuments.upload(
                    UploadChangeDocumentCommand(
                        MemberChangeActCommand(actor, changed.id, change.id, change.rowVersion),
                        MemberDocumentType.ID_SCAN,
                        null,
                        UploadedFile("application/pdf", "%PDF-1.7 change".toByteArray()),
                    ),
                )
            }
        val signed = services.seedSignedForm(organisation, admin, admitted.id)
        val imported = services.seedMemberImport(organisation, admin, marker)
        return SeededChanges(
            mapOf(
                ResourceKind.CHANGED_MEMBER to changed.id,
                ResourceKind.ADMITTED_MEMBER to admitted.id,
                ResourceKind.MEMBER_CHANGE to attached.revision.id,
                ResourceKind.MEMBER_CHANGE_DOCUMENT to attached.documentId,
            ) + seedLaterStates(organisation, admin, seeded, marker) +
                signed.first + imported.first,
            mapOf(
                "admitted_member_row_version" to admitted.rowVersion.toString(),
                "member_change_row_version" to attached.revision.rowVersion.toString(),
                "kyc_review_row_version" to "0",
                "status_request_row_version" to "0",
                "exit_row_version" to "0",
            ) + signed.second + imported.second,
        )
    }

    /** Admitted members with a due review, a pending suspension and an open exit. */
    private fun seedLaterStates(
        organisation: UUID,
        admin: UUID,
        seeded: LifecycleResourceSeeder.Seeded,
        marker: String,
    ): Map<ResourceKind, UUID> {
        val leaver = admit(seedMember(organisation, admin, seeded, marker), "$marker-X")
        return seedKycReview(organisation, admin, seeded, marker) +
            seedStatusRequest(organisation, admin, seeded, marker) +
            dsl.seedExit(organisation, admin, leaver, marker)
    }

    /** An admitted member with one due review; no pack of the seeder states an interval. */
    private fun seedKycReview(
        organisation: UUID,
        admin: UUID,
        seeded: LifecycleResourceSeeder.Seeded,
        marker: String,
    ): Map<ResourceKind, UUID> {
        val member = admit(seedMember(organisation, admin, seeded, marker), "$marker-K")
        val reviewId =
            checkNotNull(
                dsl
                    .insertInto(KYC_REVIEW)
                    .set(KYC_REVIEW.ORGANISATION_ID, organisation)
                    .set(KYC_REVIEW.MEMBER_ID, member.id)
                    .set(KYC_REVIEW.DUE_ON, LocalDate.of(2026, 1, 2))
                    .set(KYC_REVIEW.STATUS, KycReviewStatus.DUE.name)
                    .set(KYC_REVIEW.CREATED_AT, OffsetDateTime.now())
                    .set(KYC_REVIEW.UPDATED_AT, OffsetDateTime.now())
                    .returning(KYC_REVIEW.ID)
                    .fetchOne()
                    ?.id,
            )
        return mapOf(
            ResourceKind.REVIEWED_MEMBER to member.id,
            ResourceKind.MEMBER_KYC_REVIEW to reviewId,
        )
    }

    /** An admitted member with a pending suspension. */
    private fun seedStatusRequest(
        organisation: UUID,
        admin: UUID,
        seeded: LifecycleResourceSeeder.Seeded,
        marker: String,
    ): Map<ResourceKind, UUID> {
        val member = admit(seedMember(organisation, admin, seeded, marker), "$marker-S")
        val requestId =
            checkNotNull(
                dsl
                    .insertInto(MEMBER_STATUS_REQUEST)
                    .set(MEMBER_STATUS_REQUEST.ORGANISATION_ID, organisation)
                    .set(MEMBER_STATUS_REQUEST.MEMBER_ID, member.id)
                    .set(MEMBER_STATUS_REQUEST.KIND, MemberStatusChangeKind.SUSPEND.name)
                    .set(MEMBER_STATUS_REQUEST.REASON, "$marker suspension")
                    .set(MEMBER_STATUS_REQUEST.STATUS, MemberStatusRequestStatus.PENDING.name)
                    .set(MEMBER_STATUS_REQUEST.REQUESTED_BY, admin)
                    .set(MEMBER_STATUS_REQUEST.CREATED_AT, OffsetDateTime.now())
                    .set(MEMBER_STATUS_REQUEST.UPDATED_AT, OffsetDateTime.now())
                    .returning(MEMBER_STATUS_REQUEST.ID)
                    .fetchOne()
                    ?.id,
            )
        return mapOf(
            ResourceKind.SUSPENDING_MEMBER to member.id,
            ResourceKind.MEMBER_STATUS_REQUEST to requestId,
        )
    }

    private fun admit(
        member: MemberRecord,
        number: String,
    ): MemberRecord {
        dsl
            .update(MEMBER)
            .set(MEMBER.STATUS, MemberStatus.ACTIVE.name)
            .set(MEMBER.MEMBER_NUMBER, number.takeLast(MEMBER_NUMBER_LENGTH))
            .set(MEMBER.ADMITTED_ON, LocalDate.of(2024, 1, 2))
            .where(MEMBER.ID.eq(member.id))
            .execute()
        return member
    }

    /** One consent and one access request of [member]. */
    private fun seedPrivacy(
        organisation: UUID,
        admin: UUID,
        member: UUID,
    ): UUID {
        val actor = MemberActor(admin, organisation)
        return TenantDataScope.within(organisation) {
            consents.record(
                RecordConsentCommand(
                    actor = actor,
                    memberId = member,
                    purpose = ConsentPurpose.PROCESSING,
                    channel = null,
                    granted = true,
                    method = ConsentMethod.SIGNED_FORM,
                    wordingVersion = "seg-1",
                ),
            )
            dataRequests
                .open(
                    OpenDataSubjectRequestCommand(
                        actor = actor,
                        memberId = member,
                        kind = DataSubjectRequestKind.ACCESS,
                        receivedOn = null,
                        dueOn = LocalDate.of(2099, 12, 31),
                    ),
                ).id
        }
    }

    private fun rowVersions(
        member: MemberRecord,
        employed: MemberRecord,
        group: MemberRecord,
    ) = mapOf(
        "member_row_version" to member.rowVersion.toString(),
        "employed_member_row_version" to employed.rowVersion.toString(),
        "entity_member_row_version" to group.rowVersion.toString(),
    )

    /**
     * The verification of [member]'s identifier and an identity scan in the real document store,
     * with the member at the version the upload left it and the ids of the three.
     */
    private fun seedMemberRows(
        organisation: UUID,
        admin: UUID,
        member: MemberRecord,
    ): Pair<MemberRecord, Map<ResourceKind, UUID>> {
        val verification = seedVerification(organisation, admin, member.id)
        val change =
            TenantDataScope.within(organisation) {
                documents.upload(
                    UploadMemberDocumentCommand(
                        actor = MemberActor(admin, organisation),
                        memberId = member.id,
                        rowVersion = member.rowVersion,
                        type = MemberDocumentType.ID_SCAN,
                        expiresOn = null,
                        file =
                            UploadedFile(
                                "application/pdf",
                                "%PDF-1.7 segregation".toByteArray(),
                            ),
                    ),
                )
            }
        return change.member to
            mapOf(
                ResourceKind.MEMBER to member.id,
                ResourceKind.MEMBER_IDENTIFIER to verification,
                ResourceKind.MEMBER_DOCUMENT to change.documentId,
            )
    }

    private fun templateValues(template: NotificationTemplate) =
        mapOf(
            "template_event_code" to template.eventCode,
            "template_channel" to template.channel.name,
            "template_language" to template.language,
        )

    /**
     * An employer named by the marker. Its approval needs a second person the seeder does not
     * have, so it is made `ACTIVE` directly.
     */
    private fun seedEmployer(
        organisation: UUID,
        admin: UUID,
        marker: String,
    ): Employer {
        val registered =
            withRequestContext {
                employers.register(
                    RegisterEmployerCommand(
                        actor = MemberActor(admin, organisation),
                        code = marker,
                        name = marker,
                        checkOffCode = marker,
                    ),
                )
            }
        dsl
            .update(EMPLOYER)
            .set(EMPLOYER.STATUS, EmployerStatus.ACTIVE.name)
            .set(EMPLOYER.DECIDED_BY, uuidV7())
            .set(EMPLOYER.DECIDED_AT, OffsetDateTime.now())
            .where(EMPLOYER.ID.eq(registered.id))
            .execute()
        return registered
    }

    /** A second draft member with one employment, at its new version. */
    private fun seedEmployment(
        organisation: UUID,
        admin: UUID,
        seeded: LifecycleResourceSeeder.Seeded,
        marker: String,
        employer: Employer,
    ): MemberRecord {
        val member = seedMember(organisation, admin, seeded, marker)
        return TenantDataScope.within(organisation) {
            employments.replace(
                ReplaceMemberEmploymentsCommand(
                    actor = MemberActor(admin, organisation),
                    memberId = member.id,
                    rowVersion = member.rowVersion,
                    employments =
                        listOf(
                            MemberEmploymentInput(
                                employerId = employer.id,
                                payrollNumber = "SEG-1",
                                fromDate = LocalDate.of(2020, 1, 1),
                                toDate = null,
                            ),
                        ),
                ),
            )
        }
    }

    /** The tenant's own text for one SMS, holding the marker. */
    private fun seedTemplate(
        organisation: UUID,
        admin: UUID,
        marker: String,
    ): NotificationTemplate =
        withRequestContext {
            templates.put(
                PutTemplateCommand(
                    actor = NotificationActor(admin, organisation),
                    eventCode = NotificationEvent.MEMBER_ADMITTED.code,
                    channel = NotificationChannel.SMS.name,
                    language = "en",
                    content = TemplateContent(subject = null, body = marker, active = true),
                ),
            )
        }

    /** A PENDING by-law version the administrator proposed, starting next month. */
    private fun seedBylaw(
        organisation: UUID,
        admin: UUID,
    ): BylawPolicyVersion =
        withRequestContext {
            TenantDataScope.within(organisation) {
                bylaws.propose(
                    ProposeBylawCommand(
                        actor = MemberActor(admin, organisation),
                        effectiveFrom =
                            requireNotNull(businessDates.currentBusinessDate(organisation))
                                .plusMonths(1),
                        parameters =
                            listOf(
                                BylawParameterInput(
                                    "entrance_fee",
                                    mapOf("amount" to "500", "currency" to "KES"),
                                ),
                                BylawParameterInput("exit_notice_days", 60),
                                BylawParameterInput("dormancy_months", 12),
                                BylawParameterInput(
                                    "allowed_member_types",
                                    listOf("INDIVIDUAL"),
                                ),
                            ),
                    ),
                )
            }
        }

    /**
     * One check of the member's identifier, written directly: the route needs a submitted member,
     * which nothing submits yet (#543). Returns the identifier's id.
     */
    private fun seedVerification(
        organisation: UUID,
        admin: UUID,
        memberId: UUID,
    ): UUID {
        val identifier =
            checkNotNull(
                dsl.fetchValue(
                    DSL
                        .select(MEMBER_IDENTIFIER.ID)
                        .from(MEMBER_IDENTIFIER)
                        .where(MEMBER_IDENTIFIER.ORGANISATION_ID.eq(organisation))
                        .and(MEMBER_IDENTIFIER.MEMBER_ID.eq(memberId)),
                ),
            )
        JooqIdentityVerificationStore(dsl).append(
            NewIdentityVerification(
                organisationId = organisation,
                identifierId = identifier,
                source = IdentityVerificationSource.MANUAL,
                evidence =
                    IdentityEvidence(
                        outcome = VerificationOutcome.NOT_VERIFIED,
                        documentSeen = DocumentSeen.NATIONAL_ID_CARD,
                        externalReference = null,
                    ),
                fallbackReason = null,
                verifiedBy = admin,
            ),
        )
        return identifier
    }

    /** A DRAFT member of the head office, named by the marker, whom the administrator wrote. */
    private fun seedMember(
        organisation: UUID,
        admin: UUID,
        seeded: LifecycleResourceSeeder.Seeded,
        marker: String,
    ): MemberRecord =
        TenantDataScope.within(organisation) {
            val captured =
                members.capture(
                    CaptureMemberCommand(
                        actor = MemberActor(admin, organisation),
                        memberType = MemberType.INDIVIDUAL,
                        draft =
                            MemberDraft(
                                homeBranchId = checkNotNull(seeded.ids[ResourceKind.BRANCH]),
                                preferredLanguage = null,
                                person =
                                    MemberPerson(
                                        firstName = marker,
                                        middleName = null,
                                        lastName = "Member",
                                        dateOfBirth = LocalDate.of(1990, 1, 1),
                                        placeOfBirth = null,
                                        occupation = null,
                                        gender = null,
                                        maritalStatus = null,
                                        nationality = null,
                                    ),
                                addresses =
                                    listOf(
                                        MemberAddress(
                                            type = AddressType.PHYSICAL,
                                            line1 = "$marker road",
                                            line2 = null,
                                            locality = null,
                                            region = null,
                                            postalCode = null,
                                            countryCode = "KE",
                                        ),
                                    ),
                            ),
                    ),
                )
            val identified =
                identifiers.replace(
                    ReplaceMemberIdentifiersCommand(
                        actor = MemberActor(admin, organisation),
                        memberId = captured.id,
                        rowVersion = captured.rowVersion,
                        identifiers =
                            listOf(
                                MemberIdentifierInput(
                                    type = IdentifierType.EMAIL,
                                    value = "$marker@segregation.test",
                                    expiresOn = null,
                                ),
                            ),
                    ),
                )
            seedRelatedParty(MemberActor(admin, organisation), identified, marker)
        }

    /** The seeded member's next of kin, holding one envelope (#539). */
    private fun seedRelatedParty(
        actor: MemberActor,
        member: MemberRecord,
        marker: String,
    ): MemberRecord =
        relatedParties.replace(
            ReplaceRelatedPartiesCommand(
                actor = actor,
                memberId = member.id,
                rowVersion = member.rowVersion,
                parties =
                    listOf(
                        RelatedParty(
                            kind = RelationKind.NEXT_OF_KIN,
                            fullName = "$marker kin",
                            relationship = "Sibling",
                            contact = "$marker-contact",
                        ),
                    ),
            ),
        )

    /**
     * A DRAFT group member signed for by [signatory]. Inserted through the store: a group is
     * captured only under approved by-laws, and the seeded version is pending.
     */
    private fun seedGroup(
        organisation: UUID,
        admin: UUID,
        seeded: LifecycleResourceSeeder.Seeded,
        signatory: UUID,
        marker: String,
    ): MemberRecord =
        TenantDataScope.within(organisation) {
            val group =
                memberStore.insert(
                    NewMember(
                        organisationId = organisation,
                        memberType = MemberType.GROUP,
                        details =
                            MemberDetails(
                                homeBranchId = checkNotNull(seeded.ids[ResourceKind.BRANCH]),
                                displayName = "$marker group",
                                preferredLanguage = "en",
                                person = null,
                                addresses = emptyList(),
                            ),
                        createdBy = admin,
                    ),
                )
            signatories.replace(
                ReplaceMemberSignatoriesCommand(
                    actor = MemberActor(admin, organisation),
                    memberId = group.id,
                    rowVersion = group.rowVersion,
                    mandateRule = MandateRule.ANY_ONE,
                    signatories = listOf(MemberSignatoryInput(signatory, "$marker chair")),
                ),
            )
        }

    /**
     * A fresh active user, the tenant's first administrator, with no role of its own yet, and the
     * Keycloak identity link that [adminSubjectOf] names: the application resolves a token's
     * subject through that link (`findPrincipalUserByKeycloakSubject`), so without it every auth
     * probe would find no user.
     */
    private fun insertAdministrator(marker: String): UUID {
        val id = uuidV7()
        val now = OffsetDateTime.now()
        dsl
            .insertInto(USER_ACCOUNT)
            .set(USER_ACCOUNT.ID, id)
            .set(USER_ACCOUNT.USERNAME, "$marker-admin-$id")
            .set(USER_ACCOUNT.EMAIL, "$marker-admin-$id@segregation.test")
            .set(USER_ACCOUNT.DISPLAY_NAME, "$marker administrator")
            .set(USER_ACCOUNT.STATUS, "ACTIVE")
            .set(USER_ACCOUNT.CREATED_AT, now)
            .set(USER_ACCOUNT.CREATED_BY, SystemActor.ID)
            .set(USER_ACCOUNT.UPDATED_AT, now)
            .set(USER_ACCOUNT.UPDATED_BY, SystemActor.ID)
            .execute()
        dsl
            .insertInto(KEYCLOAK_IDENTITY_LINK)
            .set(KEYCLOAK_IDENTITY_LINK.USER_ID, id)
            .set(KEYCLOAK_IDENTITY_LINK.PROVIDER, "KEYCLOAK")
            .set(KEYCLOAK_IDENTITY_LINK.SUBJECT, adminSubjectOf(id))
            .set(KEYCLOAK_IDENTITY_LINK.LINKED_AT, now)
            .set(KEYCLOAK_IDENTITY_LINK.CREATED_AT, now)
            .set(KEYCLOAK_IDENTITY_LINK.UPDATED_AT, now)
            .execute()
        return id
    }

    private companion object {
        const val MARKER_PREFIX_A = "SEGA"
        const val MARKER_PREFIX_B = "SEGB"

        /** The Keycloak subject of the administrator [userId]: the token and the link agree. */
        fun adminSubjectOf(userId: UUID): String = "segregation-$userId"

        /**
         * Seeded pairs by owner connection: one per database, so one per context. A process-wide
         * map, so it grows by one entry for each segregation context the JVM builds.
         */
        val seededPairs = HashMap<DSLContext, SegregationTenants>()
    }
}

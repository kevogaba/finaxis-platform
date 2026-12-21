package com.finaxis.platform.lifecycle

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.TestRegulatoryPacks
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.datakeys.DataKeyWrapException
import com.finaxis.platform.common.datakeys.TenantDataKeyProvisioning
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.BUSINESS_DATE
import com.finaxis.platform.jooq.tables.references.CONFIGURATION_CHANGE
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.ORGANISATION_REGULATORY_BINDING
import com.finaxis.platform.jooq.tables.references.ORGANISATION_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.TENANT_DATA_KEY
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.application.AmendOrganisationDraftCommand
import com.finaxis.platform.lifecycle.application.ApproveOrganisationProvisioningCommand
import com.finaxis.platform.lifecycle.application.CapturedConfigurationChanges
import com.finaxis.platform.lifecycle.application.CreateOrganisationDraftCommand
import com.finaxis.platform.lifecycle.application.FoundationLifecycleService
import com.finaxis.platform.lifecycle.application.InitialAdministratorBootstrapService
import com.finaxis.platform.lifecycle.application.InitialAdministratorBootstrapStore
import com.finaxis.platform.lifecycle.application.OrganisationAccessStore
import com.finaxis.platform.lifecycle.application.OrganisationBootstrapStore
import com.finaxis.platform.lifecycle.application.OrganisationLifecycleProvisioningStore
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.OrganisationQueryStore
import com.finaxis.platform.lifecycle.application.OrganisationSetupRequirement
import com.finaxis.platform.lifecycle.application.Reason
import com.finaxis.platform.lifecycle.application.RejectOrganisationProvisioningCommand
import com.finaxis.platform.lifecycle.application.ReturnOrganisationForChangesCommand
import com.finaxis.platform.lifecycle.application.SubmitOrganisationForApprovalCommand
import com.finaxis.platform.regulatory.TenantRegulatoryBindings
import com.finaxis.platform.regulatory.application.bindings.RegulatoryBindingErrors
import com.finaxis.platform.regulatory.application.policy.RegulatoryPolicy
import com.finaxis.platform.regulatory.domain.RegulatoryBindingStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * The tenant approval and its regulatory binding (#512, ADR 0060 W2): an approved tenant has one
 * ACTIVE binding from its opening business date, a submission and an approval without a pending
 * binding are refused and write nothing, a return leaves the binding pending, a rejection rejects
 * it, and an approval that fails before or after the binding is activated leaves it pending. The
 * Kenyan pack is the seeded one ([TestRegulatoryPacks.KENYA]); the reserved years 2053-2058 are the
 * only future dates used.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
// Constructor injection of the beans under test (TestConstructor ALL) needs one parameter each.
@Suppress("LongParameterList")
class TenantApprovalBindingIntegrationTests(
    private val dsl: DSLContext,
    private val database: IsolatedPostgresDatabase,
    private val organisationProvisioningService: OrganisationProvisioningService,
    private val regulatoryPolicy: RegulatoryPolicy,
    private val tenantBindings: TenantRegulatoryBindings,
    private val lifecycleService: FoundationLifecycleService,
    private val lifecycleStore: OrganisationLifecycleProvisioningStore,
    private val bootstrapStore: OrganisationBootstrapStore,
    private val accessStore: OrganisationAccessStore,
    private val queryStore: OrganisationQueryStore,
    private val auditService: AuditService,
    private val adminBootstrapStore: InitialAdministratorBootstrapStore,
    private val bootstrapService: InitialAdministratorBootstrapService,
    private val permissionGuard: PermissionGuard,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    @Test
    fun `an approved tenant has one active binding from its opening date`() {
        val maker = platformOperator("bind-approve-maker")
        val checker = platformOperator("bind-approve-checker")
        val organisationId = submitted("bind-approve", maker, TestRegulatoryPacks.KENYA)

        approve(organisationId, checker)

        val openingDate = businessDateOf(organisationId)
        val bindings = bindingsOf(organisationId)
        assertEquals(1, bindings.size)
        assertEquals(RegulatoryBindingStatus.ACTIVE.name, bindings.single().status)
        assertEquals(openingDate, bindings.single().effectiveFrom)
        assertEquals(
            regulatoryPolicy.forPack(TestRegulatoryPacks.KENYA, openingDate).packVersionId,
            regulatoryPolicy.forTenant(organisationId, openingDate).packVersionId,
        )
    }

    @Test
    fun `a draft named with a business date binds from that date`() {
        val maker = platformOperator("bind-dated-maker")
        val checker = platformOperator("bind-dated-checker")
        val named = LocalDate.of(2055, 7, 18)
        // A pack of market XT, never the seeded Kenyan pack: a bound tenant moves its pack's
        // current date for the rest of the context, so the seeded pack must not be the one moved.
        val schema = RegulatorySchemaFixture(dsl, database.ownerDsl)
        val pack = schema.insertPack(marketCode = DATED_MARKET)
        schema.insertVersion(
            pack.id,
            RegulatorySchemaFixture
                .VersionRow(effectiveFrom = LocalDate.of(2053, 1, 1))
                .asStatus(RegulatoryPackVersionStatus.APPROVED),
        )
        val organisationId =
            submitted(
                "bind-dated",
                maker,
                pack.packCode,
                businessDate = named,
                countryCode = DATED_MARKET,
            )

        approve(organisationId, checker)

        assertEquals(named, businessDateOf(organisationId))
        assertEquals(named, bindingsOf(organisationId).single().effectiveFrom)
    }

    @Test
    fun `a submission without a pending binding is refused with binding_required`() {
        val maker = platformOperator("bind-submit-maker")
        val organisationId = draft("bind-submit", maker, packCode = null)

        val error = assertFailsWith<ConflictException> { submit(organisationId, maker) }

        assertEquals(RegulatoryBindingErrors.BINDING_REQUIRED, error.code)
        assertEquals(OrgStatus.DRAFT, statusOf(organisationId))
    }

    @Test
    fun `an approval without a pending binding is refused and writes nothing`() {
        val maker = platformOperator("bind-pre-maker")
        val checker = platformOperator("bind-pre-checker")
        val organisationId = submitted("bind-pre", maker, TestRegulatoryPacks.KENYA)
        // A tenant submitted before #512 has no binding: the row the submission wrote is removed.
        database.ownerDsl
            .deleteFrom(ORGANISATION_REGULATORY_BINDING)
            .where(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID.eq(organisationId))
            .execute()
        val regulatoryAuditBefore = regulatoryAuditRows(organisationId)

        val error = assertFailsWith<ConflictException> { approve(organisationId, checker) }

        assertEquals(RegulatoryBindingErrors.BINDING_REQUIRED, error.code)
        assertEquals(OrgStatus.PENDING_APPROVAL, statusOf(organisationId))
        assertEquals(0, keyCount(organisationId))
        assertEquals(0, businessDateRows(organisationId))
        assertEquals(0, startProvisioningRows(organisationId))
        assertEquals(0, activeBranchRows(organisationId))
        assertEquals(regulatoryAuditBefore, regulatoryAuditRows(organisationId))

        // The operator's recovery: return, name the pack in an amend, resubmit, approve.
        withRequestContext {
            organisationProvisioningService.returnForChanges(
                ReturnOrganisationForChangesCommand(
                    organisationId,
                    Reason.required("Name the regulatory pack"),
                    checker,
                ),
            )
        }
        amend(organisationId, maker, TestRegulatoryPacks.KENYA)
        submit(organisationId, maker)
        approve(organisationId, checker)

        assertEquals(OrgStatus.ACTIVE, statusOf(organisationId))
        assertEquals(
            RegulatoryBindingStatus.ACTIVE.name,
            bindingsOf(organisationId).single().status,
        )
    }

    @Test
    fun `a returned tenant keeps its pending binding and approves after an amend and resubmit`() {
        val maker = platformOperator("bind-return-maker")
        val checker = platformOperator("bind-return-checker")
        val organisationId = submitted("bind-return", maker, TestRegulatoryPacks.KENYA)

        withRequestContext {
            organisationProvisioningService.returnForChanges(
                ReturnOrganisationForChangesCommand(
                    organisationId,
                    Reason.required("Correct the registration details"),
                    checker,
                ),
            )
        }
        assertEquals(
            RegulatoryBindingStatus.PENDING_APPROVAL.name,
            bindingsOf(organisationId).single().status,
        )

        amend(organisationId, maker, TestRegulatoryPacks.KENYA)
        submit(organisationId, maker)
        approve(organisationId, checker)

        assertEquals(
            RegulatoryBindingStatus.ACTIVE.name,
            bindingsOf(organisationId).single().status,
        )
    }

    @Test
    fun `a rejected tenant rejects its pending binding`() {
        val maker = platformOperator("bind-reject-maker")
        val checker = platformOperator("bind-reject-checker")
        val organisationId = submitted("bind-reject", maker, TestRegulatoryPacks.KENYA)

        withRequestContext {
            organisationProvisioningService.rejectProvisioning(
                RejectOrganisationProvisioningCommand(
                    organisationId,
                    Reason.required("Failed the onboarding checks"),
                    checker,
                ),
            )
        }

        assertEquals(OrgStatus.REJECTED, statusOf(organisationId))
        assertEquals(
            RegulatoryBindingStatus.REJECTED.name,
            bindingsOf(organisationId).single().status,
        )
    }

    @Test
    fun `an approval that fails before activation leaves the binding pending`() {
        val maker = platformOperator("bind-rollback-maker")
        val checker = platformOperator("bind-rollback-checker")
        val organisationId = submitted("bind-rollback", maker, TestRegulatoryPacks.KENYA)
        // The data key is created before the binding is activated, so this failure is the one
        // that proves nothing about an activation (see the next test).
        val failing =
            serviceWith(
                tenantDataKeys =
                    TenantDataKeyProvisioning {
                        _,
                        _,
                        ->
                        throw DataKeyWrapException()
                    },
            )

        assertFailsWith<DataKeyWrapException> {
            transaction.executeWithoutResult {
                withRequestContext {
                    failing.approveProvisioning(
                        ApproveOrganisationProvisioningCommand(organisationId, actorId = checker),
                    )
                }
            }
        }

        assertEquals(OrgStatus.PENDING_APPROVAL, statusOf(organisationId))
        assertEquals(
            RegulatoryBindingStatus.PENDING_APPROVAL.name,
            bindingsOf(organisationId).single().status,
        )
    }

    @Test
    fun `an approval that fails after the binding is activated rolls the activation back`() {
        val maker = platformOperator("bind-activated-maker")
        val checker = platformOperator("bind-activated-checker")
        val organisationId = submitted("bind-activated", maker, TestRegulatoryPacks.KENYA)
        val bindingId = bindingIdOf(organisationId)
        val changesBefore = configurationChangesOf(bindingId)
        val regulatoryAuditBefore = regulatoryAuditRows(organisationId)
        // The setup check runs after the activation and before the ACTIVATE transition.
        val failing =
            serviceWith(
                accessStore =
                    object : OrganisationAccessStore by accessStore {
                        override fun missingRequiredSetup(
                            organisationId: UUID,
                        ): Set<OrganisationSetupRequirement> =
                            setOf(OrganisationSetupRequirement.ACTIVE_HEAD_OFFICE)
                    },
                tenantDataKeys = TenantDataKeyProvisioning { _, _ -> true },
            )

        assertFailsWith<ConflictException> {
            transaction.executeWithoutResult {
                withRequestContext {
                    failing.approveProvisioning(
                        ApproveOrganisationProvisioningCommand(organisationId, actorId = checker),
                    )
                }
            }
        }

        assertEquals(OrgStatus.PENDING_APPROVAL, statusOf(organisationId))
        val binding = bindingRow(organisationId)
        assertEquals(RegulatoryBindingStatus.PENDING_APPROVAL.name, binding.status)
        assertNull(binding.effectiveFrom)
        assertNull(binding.approvedBy)
        assertEquals(regulatoryAuditBefore, regulatoryAuditRows(organisationId))
        assertEquals(0, auditRows(organisationId, "regulatory_binding.approve"))
        assertEquals(changesBefore, configurationChangesOf(bindingId))
    }

    @Test
    fun `the platform organisation is refused by lifecycle before any binding is read`() {
        val checker = platformOperator("bind-platform-checker")

        val error =
            assertFailsWith<ApplicationException> {
                approve(PlatformOrganisation.ID, checker)
            }

        assertEquals("lifecycle.platform_organisation_protected", error.code)
        assertEquals(
            0,
            dsl.fetchCount(
                ORGANISATION_REGULATORY_BINDING,
                ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID.eq(PlatformOrganisation.ID),
            ),
        )
    }

    private fun draft(
        labelPrefix: String,
        maker: UUID,
        packCode: String?,
        businessDate: LocalDate? = null,
        countryCode: String = "KE",
    ): UUID =
        withRequestContext {
            organisationProvisioningService
                .createDraft(
                    CreateOrganisationDraftCommand(
                        tenantCode = "$labelPrefix-${uuidV7()}",
                        displayName = "$labelPrefix Organisation",
                        legalName = "$labelPrefix Organisation Limited",
                        registrationNumber = "${labelPrefix.uppercase()}-${uuidV7()}",
                        countryCode = countryCode,
                        baseCurrencyCode = "KES",
                        timezone = "Africa/Nairobi",
                        packCode = packCode,
                        businessDate = businessDate,
                        requestedBy = maker,
                    ),
                ).organisationId
        }

    private fun submitted(
        labelPrefix: String,
        maker: UUID,
        packCode: String?,
        businessDate: LocalDate? = null,
        countryCode: String = "KE",
    ): UUID {
        val organisationId = draft(labelPrefix, maker, packCode, businessDate, countryCode)
        submit(organisationId, maker)
        return organisationId
    }

    private fun submit(
        organisationId: UUID,
        maker: UUID,
    ) {
        withRequestContext {
            organisationProvisioningService.submitForApproval(
                SubmitOrganisationForApprovalCommand(organisationId, actorId = maker),
            )
        }
    }

    private fun approve(
        organisationId: UUID,
        checker: UUID,
    ) {
        withRequestContext {
            organisationProvisioningService.approveProvisioning(
                ApproveOrganisationProvisioningCommand(organisationId, actorId = checker),
            )
        }
    }

    /** Amends the draft of [organisationId] as [actorId], naming [packCode] (null keeps it). */
    private fun amend(
        organisationId: UUID,
        actorId: UUID,
        packCode: String?,
    ) {
        val row =
            dsl
                .select(ORGANISATION.TENANT_CODE, ORGANISATION.DISPLAY_NAME)
                .from(ORGANISATION)
                .where(ORGANISATION.ID.eq(organisationId))
                .fetchSingle()
        withRequestContext {
            organisationProvisioningService.amendDraft(
                AmendOrganisationDraftCommand(
                    organisationId = organisationId,
                    tenantCode = checkNotNull(row.value1()),
                    displayName = checkNotNull(row.value2()),
                    countryCode = "KE",
                    baseCurrencyCode = "KES",
                    timezone = "Africa/Nairobi",
                    packCode = packCode,
                    actorId = actorId,
                    requestId = uuidV7(),
                    admin = null,
                ),
            )
        }
    }

    /** The service with [accessStore] and [tenantDataKeys] swapped in; the rest is the wiring. */
    private fun serviceWith(
        accessStore: OrganisationAccessStore = this.accessStore,
        tenantDataKeys: TenantDataKeyProvisioning,
    ) = OrganisationProvisioningService(
        lifecycleService,
        lifecycleStore,
        bootstrapStore,
        accessStore,
        queryStore,
        auditService,
        adminBootstrapStore,
        bootstrapService,
        permissionGuard,
        clock,
        tenantDataKeys = tenantDataKeys,
        bindings = tenantBindings,
        configurationChanges = CapturedConfigurationChanges(),
    )

    private fun platformOperator(label: String): UUID =
        TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
            .createPlatformOperator(label)

    private fun statusOf(organisationId: UUID): String? =
        dsl
            .select(ORGANISATION.STATUS)
            .from(ORGANISATION)
            .where(ORGANISATION.ID.eq(organisationId))
            .fetchOne(ORGANISATION.STATUS)

    private fun businessDateOf(organisationId: UUID): LocalDate =
        checkNotNull(
            dsl
                .select(BUSINESS_DATE.CURRENT_BUSINESS_DATE)
                .from(BUSINESS_DATE)
                .where(BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))
                .fetchOne(BUSINESS_DATE.CURRENT_BUSINESS_DATE),
        )

    private fun businessDateRows(organisationId: UUID): Int =
        dsl.fetchCount(BUSINESS_DATE, BUSINESS_DATE.ORGANISATION_ID.eq(organisationId))

    private fun keyCount(organisationId: UUID): Int =
        dsl.fetchCount(TENANT_DATA_KEY, TENANT_DATA_KEY.ORGANISATION_ID.eq(organisationId))

    private fun startProvisioningRows(organisationId: UUID): Int =
        dsl.fetchCount(
            ORGANISATION_TRANSITION_LOG,
            ORGANISATION_TRANSITION_LOG.ENTITY_ID
                .eq(organisationId)
                .and(ORGANISATION_TRANSITION_LOG.TRANSITION_NAME.eq("START_PROVISIONING")),
        )

    private fun activeBranchRows(organisationId: UUID): Int =
        dsl.fetchCount(
            BRANCH,
            BRANCH.ORGANISATION_ID.eq(organisationId).and(BRANCH.STATUS.eq("ACTIVE")),
        )

    private fun auditRows(
        organisationId: UUID,
        action: String,
    ): Int =
        dsl.fetchCount(
            AUDIT_EVENT,
            AUDIT_EVENT.ORGANISATION_ID.eq(organisationId).and(AUDIT_EVENT.ACTION.eq(action)),
        )

    /** Every `regulatory_binding.*` audit action the tenant holds, as a sorted list. */
    private fun regulatoryAuditRows(organisationId: UUID): List<String> =
        dsl
            .select(AUDIT_EVENT.ACTION)
            .from(AUDIT_EVENT)
            .where(
                AUDIT_EVENT.ORGANISATION_ID
                    .eq(organisationId)
                    .and(AUDIT_EVENT.ACTION.like("regulatory_binding.%")),
            ).fetch(AUDIT_EVENT.ACTION)
            .filterNotNull()
            .sorted()

    private fun bindingIdOf(organisationId: UUID): UUID =
        checkNotNull(
            dsl
                .select(ORGANISATION_REGULATORY_BINDING.ID)
                .from(ORGANISATION_REGULATORY_BINDING)
                .where(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID.eq(organisationId))
                .fetchOne(ORGANISATION_REGULATORY_BINDING.ID),
        )

    /** The configuration-change rows written for one binding, as their change kinds and columns. */
    private fun configurationChangesOf(bindingId: UUID): List<String> =
        dsl
            .select(CONFIGURATION_CHANGE.CHANGE_KIND, CONFIGURATION_CHANGE.COLUMN_AFFECTED)
            .from(CONFIGURATION_CHANGE)
            .where(CONFIGURATION_CHANGE.ENTITY_ID.eq(bindingId))
            .fetch()
            .map { "${it.value1()}:${it.value2()}" }
            .sorted()

    private fun bindingRow(organisationId: UUID): BindingDetail =
        dsl
            .select(
                ORGANISATION_REGULATORY_BINDING.STATUS,
                ORGANISATION_REGULATORY_BINDING.EFFECTIVE_FROM,
                ORGANISATION_REGULATORY_BINDING.APPROVED_BY,
            ).from(ORGANISATION_REGULATORY_BINDING)
            .where(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID.eq(organisationId))
            .fetchSingle()
            .let {
                BindingDetail(
                    status = checkNotNull(it.value1()),
                    effectiveFrom = it.value2(),
                    approvedBy = it.value3(),
                )
            }

    /** The binding columns the rollback test reads beyond the status: its dates and approver. */
    private data class BindingDetail(
        val status: String,
        val effectiveFrom: LocalDate?,
        val approvedBy: UUID?,
    )

    private fun bindingsOf(organisationId: UUID): List<BindingRow> =
        dsl
            .select(
                ORGANISATION_REGULATORY_BINDING.STATUS,
                ORGANISATION_REGULATORY_BINDING.EFFECTIVE_FROM,
            ).from(ORGANISATION_REGULATORY_BINDING)
            .where(ORGANISATION_REGULATORY_BINDING.ORGANISATION_ID.eq(organisationId))
            .fetch()
            .map {
                BindingRow(
                    status = checkNotNull(it.value1()),
                    effectiveFrom = it.value2(),
                )
            }

    /** The binding columns these tests read: the status and the first date it is in force. */
    private data class BindingRow(
        val status: String,
        val effectiveFrom: LocalDate?,
    )

    /** The organisation statuses these tests compare, as the table stores them. */
    private object OrgStatus {
        const val DRAFT = "DRAFT"
        const val PENDING_APPROVAL = "PENDING_APPROVAL"
        const val ACTIVE = "ACTIVE"
        const val REJECTED = "REJECTED"
    }

    private companion object {
        /** The reserved test market a dated draft binds to (never the seeded Kenyan pack's). */
        const val DATED_MARKET = "XT"
    }
}

package com.finaxis.platform.lifecycle

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.TestRegulatoryPacks
import com.finaxis.platform.common.audit.AuditService
import com.finaxis.platform.common.audit.ConfigurationChangeRecorder
import com.finaxis.platform.common.datakeys.DataKeyWrapException
import com.finaxis.platform.common.datakeys.TenantDataKeyProvisioning
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.BRANCH
import com.finaxis.platform.jooq.tables.references.ORGANISATION
import com.finaxis.platform.jooq.tables.references.ORGANISATION_TRANSITION_LOG
import com.finaxis.platform.jooq.tables.references.ROLE
import com.finaxis.platform.jooq.tables.references.TENANT_DATA_KEY
import com.finaxis.platform.lifecycle.PermissionGuard
import com.finaxis.platform.lifecycle.application.ApproveOrganisationProvisioningCommand
import com.finaxis.platform.lifecycle.application.CreateOrganisationDraftCommand
import com.finaxis.platform.lifecycle.application.FoundationLifecycleService
import com.finaxis.platform.lifecycle.application.InitialAdministratorBootstrapService
import com.finaxis.platform.lifecycle.application.InitialAdministratorBootstrapStatus
import com.finaxis.platform.lifecycle.application.InitialAdministratorBootstrapStore
import com.finaxis.platform.lifecycle.application.OrganisationAccessStore
import com.finaxis.platform.lifecycle.application.OrganisationBootstrapStore
import com.finaxis.platform.lifecycle.application.OrganisationLifecycleProvisioningStore
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.OrganisationQueryStore
import com.finaxis.platform.lifecycle.application.SubmitOrganisationForApprovalCommand
import com.finaxis.platform.lifecycle.domain.OrganisationLifecycleState
import com.finaxis.platform.regulatory.TenantRegulatoryBindings
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Tenant approval creates the tenant's first data key in the approval transaction (#505, ADR 0060
 * W6): version 1 is `ACTIVE`, written by the approving checker, and a rolled-back approval leaves
 * no key behind.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@Suppress("LongParameterList")
class TenantApprovalDataKeyIntegrationTests(
    private val dsl: DSLContext,
    private val organisationProvisioningService: OrganisationProvisioningService,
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
    private val tenantBindings: TenantRegulatoryBindings,
    private val configurationChanges: ConfigurationChangeRecorder,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    @Test
    fun `approving a tenant creates its first data key`() {
        val maker = platformOperator("dk-approve-maker")
        val checker = platformOperator("dk-approve-checker")
        val organisationId = submittedTenant("dk-approve", maker)

        withRequestContext {
            organisationProvisioningService.approveProvisioning(
                ApproveOrganisationProvisioningCommand(organisationId, actorId = checker),
            )
        }

        val keys = keysOf(organisationId)
        assertEquals(1, keys.size)
        assertEquals(1, keys.single().keyVersion)
        assertEquals("ACTIVE", keys.single().status)
        assertEquals(checker, keys.single().createdBy)
    }

    @Test
    fun `a rolled-back approval leaves no key`() {
        val maker = platformOperator("dk-rollback-maker")
        val checker = platformOperator("dk-rollback-checker")
        val organisationId = submittedTenant("dk-rollback", maker)

        transaction.executeWithoutResult { status ->
            withRequestContext {
                organisationProvisioningService.approveProvisioning(
                    ApproveOrganisationProvisioningCommand(organisationId, actorId = checker),
                )
            }
            status.setRollbackOnly()
        }

        assertEquals(0, keysOf(organisationId).size)
    }

    @Test
    fun `a key that cannot be wrapped rolls the whole approval back`() {
        val maker = platformOperator("dk-fail-maker")
        val checker = platformOperator("dk-fail-checker")
        val organisationId = submittedTenant("dk-fail", maker)
        val failing =
            OrganisationProvisioningService(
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
                tenantDataKeys = TenantDataKeyProvisioning { _, _ -> throw DataKeyWrapException() },
                bindings = tenantBindings,
                configurationChanges = configurationChanges,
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

        assertEquals(
            OrganisationLifecycleState.PENDING_APPROVAL.name,
            dsl
                .select(ORGANISATION.STATUS)
                .from(ORGANISATION)
                .where(ORGANISATION.ID.eq(organisationId))
                .fetchOne(ORGANISATION.STATUS),
        )
        assertEquals(
            0,
            dsl.fetchCount(
                ORGANISATION_TRANSITION_LOG,
                ORGANISATION_TRANSITION_LOG.ORGANISATION_ID
                    .eq(organisationId)
                    .and(ORGANISATION_TRANSITION_LOG.TRANSITION_NAME.eq("START_PROVISIONING")),
            ),
        )
        val record = adminBootstrapStore.find(organisationId)
        assertEquals(InitialAdministratorBootstrapStatus.PENDING_ACTIVATION, record?.status)
        assertNull(record?.approvedBy)
        assertEquals(
            0,
            dsl.fetchCount(
                BRANCH,
                BRANCH.ORGANISATION_ID.eq(organisationId).and(BRANCH.STATUS.eq("ACTIVE")),
            ),
        )
        assertEquals(0, dsl.fetchCount(ROLE, ROLE.ORGANISATION_ID.eq(organisationId)))
        assertEquals(0, keysOf(organisationId).size)
    }

    /** Creates a draft as [maker] and submits it for approval, returning its organisation id. */
    private fun submittedTenant(
        labelPrefix: String,
        maker: UUID,
    ): UUID =
        withRequestContext {
            val organisationId =
                organisationProvisioningService
                    .createDraft(
                        CreateOrganisationDraftCommand(
                            packCode = TestRegulatoryPacks.KENYA,
                            tenantCode = "$labelPrefix-${uuidV7()}",
                            displayName = "$labelPrefix Organisation",
                            legalName = "$labelPrefix Organisation Limited",
                            registrationNumber = "${labelPrefix.uppercase()}-${uuidV7()}",
                            countryCode = "KE",
                            baseCurrencyCode = "KES",
                            timezone = "Africa/Nairobi",
                            requestedBy = maker,
                        ),
                    ).organisationId
            organisationProvisioningService.submitForApproval(
                SubmitOrganisationForApprovalCommand(organisationId, actorId = maker),
            )
            organisationId
        }

    private fun platformOperator(label: String): UUID =
        TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
            .createPlatformOperator(label)

    private fun keysOf(organisationId: UUID) =
        dsl
            .selectFrom(TENANT_DATA_KEY)
            .where(TENANT_DATA_KEY.ORGANISATION_ID.eq(organisationId))
            .fetch()
            .map { row ->
                DataKeyRow(
                    keyVersion = row.keyVersion,
                    status = row.status,
                    createdBy = row.createdBy,
                )
            }

    private data class DataKeyRow(
        val keyVersion: Int?,
        val status: String?,
        val createdBy: UUID?,
    )
}

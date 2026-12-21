package com.finaxis.platform.lifecycle

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.TestRegulatoryPacks
import com.finaxis.platform.common.audit.ConfigurationChangeRows
import com.finaxis.platform.common.audit.RecordedChange
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.lifecycle.application.ApproveOrganisationProvisioningCommand
import com.finaxis.platform.lifecycle.application.CreateOrganisationDraftCommand
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.application.SubmitOrganisationForApprovalCommand
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * A tenant's configuration log starts with its first write (regulatory follow-up 2; #504, ADR 0060
 * D9). The requester's initial settings are recorded in the draft's transaction, attributed to the
 * requester; the platform's default settings are recorded at approval, as a system write that the
 * approving checker approved. A rolled-back write leaves no change row behind.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class TenantProvisioningConfigurationChangeIntegrationTests(
    private val dsl: DSLContext,
    private val organisationProvisioningService: OrganisationProvisioningService,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)
    private val rows = ConfigurationChangeRows(dsl)

    @Test
    fun `the requester's initial settings are recorded as additions attributed to the requester`() {
        val maker = platformOperator("cc-init-maker")
        val organisationId =
            withRequestContext {
                createDraft("cc-init", maker, mapOf(DEFAULT_TIMEZONE to "Africa/Nairobi"))
            }

        val recorded =
            rows.forEntity(organisationId, organisationId).single {
                it.isColumn(DEFAULT_TIMEZONE)
            }
        assertEquals("ADD", recorded.changeKind)
        assertEquals("USER", recorded.actorType)
        assertEquals(maker, recorded.actorUserId)
        assertNull(recorded.approvedBy)
        assertNull(recorded.oldJson)
        assertEquals("\"Africa/Nairobi\"", recorded.newJson)
        assertEquals(false, recorded.valueMasked)
    }

    @Test
    fun `approval records the default settings as a system write approved by the checker`() {
        val maker = platformOperator("cc-approve-maker")
        val checker = platformOperator("cc-approve-checker")
        val organisationId = withRequestContext { submittedTenant("cc-approve", maker, emptyMap()) }

        withRequestContext {
            organisationProvisioningService.approveProvisioning(
                ApproveOrganisationProvisioningCommand(organisationId, actorId = checker),
            )
        }

        val recorded =
            rows
                .forEntity(
                    organisationId,
                    organisationId,
                ).single { it.isColumn(DEFAULT) }
        assertEquals("ADD", recorded.changeKind)
        assertEquals("SYSTEM", recorded.actorType)
        assertNull(recorded.actorUserId)
        assertEquals(checker, recorded.approvedBy)
        assertEquals("\"true\"", recorded.newJson)
    }

    @Test
    fun `a rolled-back approval leaves no default-settings change row`() {
        val maker = platformOperator("cc-rollback-maker")
        val checker = platformOperator("cc-rollback-checker")
        val organisationId =
            withRequestContext { submittedTenant("cc-rollback", maker, emptyMap()) }

        transaction.executeWithoutResult { status ->
            withRequestContext {
                organisationProvisioningService.approveProvisioning(
                    ApproveOrganisationProvisioningCommand(organisationId, actorId = checker),
                )
            }
            status.setRollbackOnly()
        }

        assertEquals(
            emptyList(),
            rows.forEntity(organisationId, organisationId).filter {
                it.isColumn(DEFAULT)
            },
        )
    }

    @Test
    fun `a rolled-back draft leaves no initial-settings change row`() {
        val maker = platformOperator("cc-draft-rollback")
        var organisationId: UUID? = null

        transaction.executeWithoutResult { status ->
            organisationId =
                withRequestContext {
                    createDraft(
                        "cc-draft-rollback",
                        maker,
                        mapOf(DEFAULT_TIMEZONE to "Africa/Nairobi"),
                    )
                }
            status.setRollbackOnly()
        }

        val id = assertNotNull(organisationId)
        assertEquals(emptyList(), rows.forEntity(id, id))
    }

    private fun createDraft(
        labelPrefix: String,
        maker: UUID,
        initialSettings: Map<String, String>,
    ): UUID =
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
                    initialSettings = initialSettings,
                    requestedBy = maker,
                ),
            ).organisationId

    /** Creates a draft as [maker] with [initialSettings] and submits it for approval. */
    private fun submittedTenant(
        labelPrefix: String,
        maker: UUID,
        initialSettings: Map<String, String>,
    ): UUID {
        val organisationId = createDraft(labelPrefix, maker, initialSettings)
        organisationProvisioningService.submitForApproval(
            SubmitOrganisationForApprovalCommand(organisationId, actorId = maker),
        )
        return organisationId
    }

    private fun platformOperator(label: String): UUID =
        TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
            .createPlatformOperator(label)

    private fun RecordedChange.isColumn(column: String): Boolean = columnAffected == column

    private companion object {
        const val DEFAULT_TIMEZONE = "default_timezone"
        const val DEFAULT = "settings.operational"
    }
}

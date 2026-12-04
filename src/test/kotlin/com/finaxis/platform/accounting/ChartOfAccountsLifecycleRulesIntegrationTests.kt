package com.finaxis.platform.accounting

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.ControlSubledgerKind
import com.finaxis.platform.accounting.application.ChartOfAccountsService
import com.finaxis.platform.accounting.application.CreateGlAccountCommand
import com.finaxis.platform.accounting.application.GlAccountStore
import com.finaxis.platform.accounting.application.Patch
import com.finaxis.platform.accounting.application.UpdateGlAccountCommand
import com.finaxis.platform.accounting.domain.AccountClass
import com.finaxis.platform.accounting.domain.AccountCode
import com.finaxis.platform.accounting.domain.AccountUsage
import com.finaxis.platform.accounting.domain.ChartHierarchyPolicy
import com.finaxis.platform.accounting.domain.GlAccount
import com.finaxis.platform.accounting.domain.GlAccountStatus
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.jooq.tables.references.GL_ACCOUNT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The chart's placement and audit rules (#368: COA-08, COA-09, COA-10).
 *
 * - A child may be placed only under an `ACTIVE` parent, at creation and when a draft is moved.
 * - A position is fixed once an account leaves `DRAFT`: an approved account is never re-parented,
 *   because every statement and trial balance nests by the live parent chain, so a move would
 *   re-nest the roll-up of periods already reported.
 * - Creating and amending an account is audited, a rename of an approved account at `HIGH`, and
 *   never with the account's name or description (#366: they are typed text).
 *
 * Statuses are written straight to `gl_account` where a scenario is about what a state allows and
 * not about how the account reached it; the lifecycle that gets an account there is
 * `GlAccountLifecycleIntegrationTests`'s.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ChartOfAccountsLifecycleRulesIntegrationTests(
    private val chart: ChartOfAccountsService,
    private val accounts: GlAccountStore,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)

    // ---- COA-09: the parent must be active ----------------------------------------------------

    @Test
    fun `a child is created only under an active parent`() {
        val organisationId = tenants.createActiveOrganisation("rules-parent-status", ACTOR)
        val parent = withRequestContext { chart.create(header(organisationId, "1000")) }

        listOf(
            GlAccountStatus.DRAFT to "1010",
            GlAccountStatus.PENDING_APPROVAL to "1011",
            GlAccountStatus.INACTIVE to "1012",
        ).forEach { (status, code) ->
            setStatus(parent.id, status)

            val failure =
                assertFailsWith<ApplicationException>("a $status parent must be refused") {
                    withRequestContext {
                        chart.create(postable(organisationId, code, parent = parent.id))
                    }
                }

            assertEquals(ChartHierarchyPolicy.PARENT_NOT_ACTIVE, failure.code, "$status")
            assertNull(accounts.findByCode(organisationId, AccountCode(code)), "$status")
        }

        // The positive control: the same parent, approved, takes the same child.
        setStatus(parent.id, GlAccountStatus.ACTIVE)
        val child =
            withRequestContext {
                chart.create(postable(organisationId, "1013", parent = parent.id))
            }
        assertEquals(parent.id, child.parentAccountId)
        assertEquals(GlAccountStatus.DRAFT, child.status)
    }

    @Test
    fun `a draft is moved only under an active parent`() {
        val organisationId = tenants.createActiveOrganisation("rules-move-parent", ACTOR)
        val draftParent = withRequestContext { chart.create(header(organisationId, "1000")) }
        val activeParent = activeHeader(organisationId, "2000")
        val child = withRequestContext { chart.create(postable(organisationId, "1010")) }

        val failure =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    chart.update(move(organisationId, child.id, Patch.Set(draftParent.id)))
                }
            }
        assertEquals(ChartHierarchyPolicy.PARENT_NOT_ACTIVE, failure.code)
        assertNull(accounts.findById(organisationId, child.id)?.parentAccountId)

        withRequestContext {
            chart.update(move(organisationId, child.id, Patch.Set(activeParent.id)))
        }
        assertEquals(activeParent.id, accounts.findById(organisationId, child.id)?.parentAccountId)
    }

    @Test
    fun `an update that does not move the account does not re-judge its parent`() {
        // The escape hatch for a withdrawn control account is an update of an INACTIVE account.
        // Its parent may itself be withdrawn by then, and the amendment moves nothing, so the
        // placement rules - which now include "the parent is active" - must not run on it.
        val organisationId = tenants.createActiveOrganisation("rules-no-rejudge", ACTOR)
        val parent = activeHeader(organisationId, "1000")
        val child =
            withRequestContext {
                chart.create(postable(organisationId, "1010", parent = parent.id))
            }
        setStatus(child.id, GlAccountStatus.ACTIVE)
        setStatus(parent.id, GlAccountStatus.INACTIVE)

        withRequestContext {
            chart.update(
                UpdateGlAccountCommand(
                    organisationId = organisationId,
                    actorId = ACTOR,
                    accountId = child.id,
                    name = "Renamed beneath a withdrawn header",
                ),
            )
        }

        assertEquals(
            "Renamed beneath a withdrawn header",
            accounts.findById(organisationId, child.id)?.name,
        )
    }

    // ---- COA-08: position is frozen at submission ----------------------------------------------

    @Test
    fun `an account that has left draft cannot be re-parented`() {
        val organisationId = tenants.createActiveOrganisation("rules-frozen", ACTOR)
        val parent = activeHeader(organisationId, "1000")
        val other = activeHeader(organisationId, "2000")
        val child =
            withRequestContext {
                chart.create(postable(organisationId, "1010", parent = parent.id))
            }

        listOf(
            GlAccountStatus.PENDING_APPROVAL,
            GlAccountStatus.ACTIVE,
            GlAccountStatus.INACTIVE,
        ).forEach { status ->
            setStatus(child.id, status)
            listOf<Patch<UUID?>>(Patch.Set(other.id), Patch.Set(null)).forEach { target ->
                val failure =
                    assertFailsWith<ConflictException>("a $status account moving to $target") {
                        withRequestContext { chart.update(move(organisationId, child.id, target)) }
                    }

                assertEquals(ChartHierarchyPolicy.POSITION_FROZEN, failure.code, "$status")
            }
            assertEquals(
                parent.id,
                accounts.findById(organisationId, child.id)?.parentAccountId,
                "a refused move must leave the account where it was ($status)",
            )
        }
    }

    @Test
    fun `an approved account still takes a rename, and restating its parent is no move`() {
        val organisationId = tenants.createActiveOrganisation("rules-frozen-rename", ACTOR)
        val parent = activeHeader(organisationId, "1000")
        val child =
            withRequestContext {
                chart.create(postable(organisationId, "1010", parent = parent.id))
            }
        setStatus(child.id, GlAccountStatus.ACTIVE)

        withRequestContext {
            chart.update(
                UpdateGlAccountCommand(
                    organisationId = organisationId,
                    actorId = ACTOR,
                    accountId = child.id,
                    name = "Cash on hand",
                    parentAccountId = Patch.Set(parent.id),
                ),
            )
        }

        val reread = requireNotNull(accounts.findById(organisationId, child.id))
        assertEquals("Cash on hand", reread.name)
        assertEquals(parent.id, reread.parentAccountId)
    }

    @Test
    fun `a draft is still re-parented freely, the one state whose position is not fixed`() {
        val organisationId = tenants.createActiveOrganisation("rules-draft-move", ACTOR)
        val first = activeHeader(organisationId, "1000")
        val second = activeHeader(organisationId, "2000")
        val child =
            withRequestContext {
                chart.create(postable(organisationId, "1010", parent = first.id))
            }

        withRequestContext { chart.update(move(organisationId, child.id, Patch.Set(second.id))) }
        assertEquals(second.id, accounts.findById(organisationId, child.id)?.parentAccountId)

        withRequestContext { chart.update(move(organisationId, child.id, Patch.Set(null))) }
        assertNull(accounts.findById(organisationId, child.id)?.parentAccountId)
    }

    // ---- COA-10: create, update and rename are audited ------------------------------------------

    @Test
    fun `creating an account is audited, with its length and never its name`() {
        val organisationId = tenants.createActiveOrganisation("rules-audit-create", ACTOR)
        val parent = activeHeader(organisationId, "1000")

        val created =
            withRequestContext {
                chart.create(
                    postable(organisationId, "1010", parent = parent.id)
                        .copy(name = "Petty cash float", description = "Kept at the front desk"),
                )
            }

        val row = auditRow(organisationId, "gl_account.create", created.id)
        assertEquals(created.id, row.entityId)
        assertEquals("GL_ACCOUNT", row.entityType)
        assertEquals(ACTOR, row.actorUserId)
        assertEquals("SUCCESS", row.outcome)
        assertEquals("MEDIUM", row.severity)
        assertEquals("1010", row.metadata["accountCode"].asText())
        assertEquals("DRAFT", row.metadata["status"].asText())
        assertEquals(16, row.metadata["nameLength"].asInt(), "the length of 'Petty cash float'")
        assertEquals(parent.id.toString(), row.metadata["parentAccountId"].asText())
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            organisationId,
            "Petty cash float",
            "Kept at the front desk",
        )
    }

    @Test
    fun `amending a draft is audited with the fields it changed`() {
        val organisationId = tenants.createActiveOrganisation("rules-audit-draft", ACTOR)
        val account = withRequestContext { chart.create(postable(organisationId, "1010")) }

        withRequestContext {
            chart.update(
                UpdateGlAccountCommand(
                    organisationId = organisationId,
                    actorId = ACTOR,
                    accountId = account.id,
                    code = AccountCode("1011"),
                    description = Patch.Set("Moved to a new range"),
                ),
            )
        }

        val row = auditRow(organisationId, "gl_account.update", account.id)
        assertEquals(account.id, row.entityId)
        assertEquals("MEDIUM", row.severity, "a draft nobody approved yet is an ordinary edit")
        assertEquals("1011", row.metadata["accountCode"].asText(), "the code after the amendment")
        assertEquals("DRAFT", row.metadata["status"].asText())
        assertEquals(0, row.metadata["amendedFromRowVersion"].asInt())
        assertEquals(
            listOf("CODE", "DESCRIPTION"),
            row.metadata["changedFields"].map { it.asText() },
        )
        assertTrue(!row.metadata.has("nameLength"), "the name did not change, so it has no length")
        AccountingAuditScan.assertCarriesNoFreeText(dsl, organisationId, "Moved to a new range")
    }

    @Test
    fun `renaming an approved account is audited at high severity, without its name`() {
        // COA-10's example: "Cash" renamed to "Suspense" by an actor holding only
        // gl_account.update, with no checker. The row has to show that it happened, to which
        // account, by whom and at what severity; the old and new names are typed text and stay
        // out of it (#366).
        val organisationId = tenants.createActiveOrganisation("rules-audit-rename", ACTOR)
        val account =
            withRequestContext {
                chart.create(postable(organisationId, "1010").copy(name = "Cash at bank"))
            }
        setStatus(account.id, GlAccountStatus.ACTIVE)

        withRequestContext {
            chart.update(
                UpdateGlAccountCommand(
                    organisationId = organisationId,
                    actorId = ACTOR,
                    accountId = account.id,
                    name = "Suspense account",
                ),
            )
        }

        val row = auditRow(organisationId, "gl_account.update", account.id)
        assertEquals(account.id, row.entityId)
        assertEquals(ACTOR, row.actorUserId)
        assertEquals("HIGH", row.severity, "an approved account's name is on every report")
        assertEquals("ACTIVE", row.metadata["status"].asText())
        assertEquals(listOf("NAME"), row.metadata["changedFields"].map { it.asText() })
        assertEquals(16, row.metadata["nameLength"].asInt(), "the length of 'Suspense account'")
        AccountingAuditScan.assertCarriesNoFreeText(
            dsl,
            organisationId,
            "Suspense account",
            "Cash at bank",
        )
    }

    @Test
    fun `a withdrawn account's amendment is audited at high severity too`() {
        // The one amendment a withdrawn account takes is releasing its control classification,
        // which a reconciliation proof is keyed on: as findable as a rename.
        val organisationId = tenants.createActiveOrganisation("rules-audit-release", ACTOR)
        val account =
            withRequestContext {
                chart.create(
                    postable(organisationId, "2100")
                        .copy(
                            accountClass = AccountClass.LIABILITY,
                            isControlAccount = true,
                            controlSubledgerKind = ControlSubledgerKind.SAVINGS_DEPOSITS,
                        ),
                )
            }
        setStatus(account.id, GlAccountStatus.INACTIVE)

        withRequestContext {
            chart.update(
                UpdateGlAccountCommand(
                    organisationId = organisationId,
                    actorId = ACTOR,
                    accountId = account.id,
                    isControlAccount = false,
                    controlSubledgerKind = Patch.Set(null),
                ),
            )
        }

        val row = auditRow(organisationId, "gl_account.update", account.id)
        assertEquals("HIGH", row.severity)
        assertEquals("INACTIVE", row.metadata["status"].asText())
        assertEquals(
            listOf("CONTROL_CLASSIFICATION"),
            row.metadata["changedFields"].map { it.asText() },
        )
    }

    @Test
    fun `an amendment that changes no field writes nothing and leaves no audit row`() {
        // #395: "no-op" is an amendment whose changedFields would be empty - every field restated
        // with the value it already holds, or none named at all. It is still authorised and
        // validated, but it neither writes the row (no row_version or updated_by moves) nor
        // records a gl_account.update row that would say an approved account changed when it did
        // not.
        val organisationId = tenants.createActiveOrganisation("rules-audit-no-op", ACTOR)
        val account = withRequestContext { chart.create(postable(organisationId, "1010")) }
        setStatus(account.id, GlAccountStatus.ACTIVE)
        val before = assertNotNull(accounts.findById(organisationId, account.id))

        val restated =
            withRequestContext {
                chart.update(
                    UpdateGlAccountCommand(
                        organisationId = organisationId,
                        actorId = ACTOR,
                        accountId = account.id,
                        code = before.code,
                        name = before.name,
                        description = Patch.Set(before.description),
                        parentAccountId = Patch.Set(before.parentAccountId),
                        manualPostingAllowed = before.manualPostingAllowed,
                    ),
                )
            }
        withRequestContext {
            chart.update(
                UpdateGlAccountCommand(
                    organisationId = organisationId,
                    actorId = ACTOR,
                    accountId = account.id,
                ),
            )
        }

        assertEquals(0, auditRows(organisationId, "gl_account.update").size)
        assertEquals(before.rowVersion, restated.rowVersion, "the returned row is the stored one")
        assertEquals(
            before.rowVersion,
            accounts.findById(organisationId, account.id)?.rowVersion,
            "a no-op amendment does not write the row",
        )
    }

    @Test
    fun `a refused amendment or creation leaves no audit row`() {
        val organisationId = tenants.createActiveOrganisation("rules-audit-refused", ACTOR)
        val account = withRequestContext { chart.create(postable(organisationId, "1010")) }
        setStatus(account.id, GlAccountStatus.ACTIVE)
        val created = auditRows(organisationId, "gl_account.create").size

        assertFailsWith<ConflictException> {
            withRequestContext {
                chart.update(
                    UpdateGlAccountCommand(
                        organisationId = organisationId,
                        actorId = ACTOR,
                        accountId = account.id,
                        usage = AccountUsage.HEADER,
                    ),
                )
            }
        }
        assertFailsWith<ConflictException> {
            withRequestContext { chart.create(postable(organisationId, "1010")) }
        }

        assertEquals(0, auditRows(organisationId, "gl_account.update").size)
        assertEquals(created, auditRows(organisationId, "gl_account.create").size)
    }

    // ---- helpers ------------------------------------------------------------------------------

    private fun move(
        organisationId: UUID,
        accountId: UUID,
        parent: Patch<UUID?>,
    ) = UpdateGlAccountCommand(
        organisationId = organisationId,
        actorId = ACTOR,
        accountId = accountId,
        parentAccountId = parent,
    )

    private fun activeHeader(
        organisationId: UUID,
        code: String,
    ): GlAccount {
        val created = withRequestContext { chart.create(header(organisationId, code)) }
        setStatus(created.id, GlAccountStatus.ACTIVE)
        return created.copy(status = GlAccountStatus.ACTIVE)
    }

    private fun setStatus(
        accountId: UUID,
        status: GlAccountStatus,
    ) {
        dsl
            .update(GL_ACCOUNT)
            .set(GL_ACCOUNT.STATUS, status.name)
            .where(GL_ACCOUNT.ID.eq(accountId))
            .execute()
    }

    private fun header(
        organisationId: UUID,
        code: String,
    ) = CreateGlAccountCommand(
        organisationId = organisationId,
        actorId = ACTOR,
        code = AccountCode(code),
        name = "Header $code",
        accountClass = AccountClass.ASSET,
        usage = AccountUsage.HEADER,
    )

    private fun postable(
        organisationId: UUID,
        code: String,
        parent: UUID? = null,
    ) = CreateGlAccountCommand(
        organisationId = organisationId,
        actorId = ACTOR,
        code = AccountCode(code),
        name = "Account $code",
        accountClass = AccountClass.ASSET,
        usage = AccountUsage.POSTABLE,
        parentAccountId = parent,
    )

    /** The one row of [action] about [accountId]: a tenant's setup writes rows of its own. */
    private fun auditRow(
        organisationId: UUID,
        action: String,
        accountId: UUID,
    ): AuditRow = auditRows(organisationId, action).single { it.entityId == accountId }

    private fun auditRows(
        organisationId: UUID,
        action: String,
    ): List<AuditRow> =
        dsl
            .select(
                AUDIT_EVENT.ENTITY_ID,
                AUDIT_EVENT.ENTITY_TYPE,
                AUDIT_EVENT.ACTOR_USER_ID,
                AUDIT_EVENT.OUTCOME,
                AUDIT_EVENT.SEVERITY,
                AUDIT_EVENT.METADATA_JSONB,
            ).from(AUDIT_EVENT)
            .where(AUDIT_EVENT.ORGANISATION_ID.eq(organisationId))
            .and(AUDIT_EVENT.ACTION.eq(action))
            .orderBy(AUDIT_EVENT.ID)
            .fetch { record ->
                AuditRow(
                    entityId = requireNotNull(record.get(AUDIT_EVENT.ENTITY_ID)),
                    entityType = record.get(AUDIT_EVENT.ENTITY_TYPE)!!,
                    actorUserId = record.get(AUDIT_EVENT.ACTOR_USER_ID),
                    outcome = record.get(AUDIT_EVENT.OUTCOME)!!,
                    severity = record.get(AUDIT_EVENT.SEVERITY)!!,
                    metadata =
                        MAPPER.readTree(
                            assertNotNull(record.get(AUDIT_EVENT.METADATA_JSONB)).data(),
                        ),
                )
            }

    private data class AuditRow(
        val entityId: UUID,
        val entityType: String,
        val actorUserId: UUID?,
        val outcome: String,
        val severity: String,
        val metadata: JsonNode,
    )

    private companion object {
        /** The `V3` bootstrap administrator: `audit_event.actor_user_id` is a real foreign key. */
        val ACTOR: UUID = UUID.fromString("11111111-1111-1111-1111-111111111111")

        val MAPPER = ObjectMapper()
    }
}

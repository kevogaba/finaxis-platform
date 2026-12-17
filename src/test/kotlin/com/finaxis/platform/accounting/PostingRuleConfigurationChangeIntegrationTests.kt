package com.finaxis.platform.accounting

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.rules.AmendPostingRuleVersionCommand
import com.finaxis.platform.accounting.application.rules.PostingRuleService
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.common.audit.ConfigurationChangeRows
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.format.DateTimeFormatter
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Posting rules record their changes in `configuration_change` (#504, ADR 0060 D9): the rule's
 * creation, a version's creation and draft amendment including its legs, and every transition,
 * the supersession an approval causes included. Each write's rows commit or roll back with it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PostingRuleConfigurationChangeIntegrationTests(
    private val rules: PostingRuleService,
    dsl: DSLContext,
    transactionManager: PlatformTransactionManager,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val fx =
        PostingRuleFixture(
            dsl,
            rules,
            TenantAdminOrganisationFixture(organisationProvisioningService, dsl),
            JournalSchemaFixture(dsl),
        )
    private val tx = TransactionTemplate(transactionManager)
    private val rows = ConfigurationChangeRows(dsl)
    private val dateFormat = DateTimeFormatter.ofPattern("dd-MM-yyyy")

    @Test
    fun `creating a rule records its columns`() {
        val t = fx.provisionTenant("cc-rule-create", fx.newUser("cc"))

        val recorded = rows.forEntity(t.organisationId, t.ruleId)

        assertEquals(
            mapOf(
                "rule_code" to "SAVINGS-DEPOSIT",
                "rule_name" to "Rule SAVINGS-DEPOSIT",
                "event_code" to "SAVINGS_DEPOSIT",
            ),
            recorded.associate { it.columnAffected to it.newText },
        )
        assertTrue(recorded.all { it.changeKind == "ADD" && it.tableAffected == "posting_rule" })
    }

    @Test
    fun `creating a version records its columns and its leg set`() {
        val t = fx.provisionTenant("cc-rule-version", fx.newUser("cc"))
        val version = fx.draftVersion(t, from = t.businessDate.plusDays(1))

        val recorded = rows.forEntity(t.organisationId, version.id)

        assertEquals(
            listOf("posting_rule_id", "version_number", "status", "effective_from", "legs"),
            recorded.map { it.columnAffected },
        )
        val legs = recorded.single { it.columnAffected == "legs" }
        assertEquals("posting_rule_leg", legs.tableAffected)
        assertEquals(
            listOf(1, 2),
            ObjectMapper().readTree(legs.newJson).map { it["leg_number"].asInt() },
        )
        assertEquals(
            t.businessDate.plusDays(1).format(dateFormat),
            recorded.single { it.columnAffected == "effective_from" }.newText,
        )
    }

    @Test
    fun `amending a draft records only what changed`() {
        val t = fx.provisionTenant("cc-rule-amend", fx.newUser("cc"))
        val version = fx.draftVersion(t, from = t.businessDate.plusDays(1))
        val before = rows.forEntity(t.organisationId, version.id).size

        withRequestContext {
            rules.amendDraft(
                AmendPostingRuleVersionCommand(
                    organisationId = t.organisationId,
                    actorId = t.maker,
                    versionId = version.id,
                    effectiveFrom = t.businessDate.plusDays(2),
                    expectedRowVersion = version.rowVersion,
                    legs = fx.legs(t),
                ),
            )
        }

        assertEquals(
            listOf("effective_from"),
            rows.forEntity(t.organisationId, version.id).drop(before).map { it.columnAffected },
        )
    }

    @Test
    fun `amending a draft's legs records the whole leg set as one changed row`() {
        val t = fx.provisionTenant("cc-rule-legs", fx.newUser("cc"))
        val version = fx.draftVersion(t, from = t.businessDate.plusDays(1))
        val before = rows.forEntity(t.organisationId, version.id).size

        withRequestContext {
            rules.amendDraft(
                AmendPostingRuleVersionCommand(
                    organisationId = t.organisationId,
                    actorId = t.maker,
                    versionId = version.id,
                    effectiveFrom = t.businessDate.plusDays(1),
                    expectedRowVersion = version.rowVersion,
                    legs = fx.legs(t, feeShare = "10"),
                ),
            )
        }

        val recorded = rows.forEntity(t.organisationId, version.id).drop(before)
        assertEquals(listOf("legs"), recorded.map { it.columnAffected })
        assertEquals("posting_rule_leg", recorded.single().tableAffected)
        assertEquals("MODIFY", recorded.single().changeKind)
    }

    @Test
    fun `approving a successor records both versions' changes with the checker as approver`() {
        val t = fx.provisionTenant("cc-rule-supersede", fx.newUser("cc"))
        val head = fx.activate(t, fx.draftVersion(t, from = t.businessDate.minusYears(1)))
        val successor = fx.draftVersion(t, from = t.businessDate.plusDays(1), feeShare = "10")
        fx.submit(t, successor)
        val headBefore = rows.forEntity(t.organisationId, head.id).size

        withRequestContext { rules.approve(fx.transition(t, successor.id, t.checker)) }

        val headRows = rows.forEntity(t.organisationId, head.id).drop(headBefore)
        assertEquals(
            setOf(
                Triple("status", "ACTIVE", "SUPERSEDED"),
                Triple("effective_to", null, t.businessDate.format(dateFormat)),
            ),
            headRows.map { Triple(it.columnAffected, it.oldText, it.newText) }.toSet(),
        )
        assertEquals("null", headRows.single { it.columnAffected == "effective_to" }.oldJson)
        val successorStatus = rows.forEntity(t.organisationId, successor.id).last()
        assertEquals(
            "PENDING_APPROVAL" to "ACTIVE",
            successorStatus.oldText to successorStatus.newText,
        )
        assertTrue((headRows + successorStatus).all { it.approvedBy == t.checker })
    }

    @Test
    fun `a submission records the status change with no approver`() {
        val t = fx.provisionTenant("cc-rule-submit", fx.newUser("cc"))
        val version = fx.draftVersion(t, from = t.businessDate.plusDays(1))
        val before = rows.forEntity(t.organisationId, version.id).size

        fx.submit(t, version)

        val recorded = rows.forEntity(t.organisationId, version.id).drop(before)
        assertEquals(
            listOf(Triple("status", "DRAFT", "PENDING_APPROVAL")),
            recorded.map { Triple(it.columnAffected, it.oldText, it.newText) },
        )
        assertTrue(recorded.all { it.approvedBy == null && it.actorUserId == t.maker })
    }

    @Test
    fun `retiring an active version records its status and closing date with no approver`() {
        val t = fx.provisionTenant("cc-rule-retire", fx.newUser("cc"))
        val head = fx.activate(t, fx.draftVersion(t, from = t.businessDate.minusYears(1)))
        val retirer = fx.approver(t, "cc-retirer")
        val before = rows.forEntity(t.organisationId, head.id).size

        fx.retire(t, head.id, retirer, reason = "Product withdrawn")

        val added = rows.forEntity(t.organisationId, head.id).drop(before)
        assertEquals(
            setOf(
                Triple("status", "ACTIVE", "RETIRED"),
                Triple("effective_to", null, t.businessDate.format(dateFormat)),
            ),
            added.map { Triple(it.columnAffected, it.oldText, it.newText) }.toSet(),
        )
        assertTrue(added.all { it.approvedBy == null && it.actorUserId == retirer })
    }

    @Test
    fun `a rolled-back approval leaves no change row`() {
        val t = fx.provisionTenant("cc-rule-rollback", fx.newUser("cc"))
        val version = fx.draftVersion(t, from = t.businessDate.plusDays(1))
        fx.submit(t, version)
        val before = rows.forEntity(t.organisationId, version.id).size

        tx.execute {
            withRequestContext { rules.approve(fx.transition(t, version.id, t.checker)) }
            it.setRollbackOnly()
        }

        assertEquals(before, rows.forEntity(t.organisationId, version.id).size)
    }
}

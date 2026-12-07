package com.finaxis.platform.accounting

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.accounting.application.ledger.JournalReversalService
import com.finaxis.platform.accounting.application.ledger.PostingEngine
import com.finaxis.platform.accounting.application.ledger.PostingTransactionBoundary
import com.finaxis.platform.accounting.application.posting.PostingService
import com.finaxis.platform.accounting.domain.AccountingAuditActions
import com.finaxis.platform.accounting.domain.AccountingPermissions
import com.finaxis.platform.accounting.schema.JournalSchemaFixture
import com.finaxis.platform.accounting.support.AccountingAuditScan
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.jooq.tables.references.AUDIT_EVENT
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.interceptor.TransactionAspectSupport
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A reversal replayed for an actor who did not make it leaves an audit row (#405).
 *
 * Since #398 a reversal of an already-reversed journal with the same asserted inputs is answered by
 * the engine's fingerprint (ADR 0023) with the original receipt, `replayed = true`. The fingerprint
 * excludes the actor, so a second person holding `journal.reverse` who asks for the same reversal
 * gets that receipt too, and nothing recorded that they asked. Now one `journal.reverse_replayed`
 * row (`HIGH`, identifiers only) names them, the original journal and the reversal; a retry by the
 * reverser themselves (a lost response) still writes nothing, and the row is written in the
 * caller's transaction, so it rolls back with it.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ReversalReplayAuditIntegrationTests(
    engine: PostingEngine,
    private val postingService: PostingService,
    private val reversals: JournalReversalService,
    private val postings: PostingTransactionBoundary,
    private val dsl: DSLContext,
    organisationProvisioningService: OrganisationProvisioningService,
) {
    private val tenants = TenantAdminOrganisationFixture(organisationProvisioningService, dsl)
    private val fx =
        JournalReversalFixture(dsl, engine, tenants, JournalSchemaFixture(dsl), postings)

    @Test
    fun `a replay for another permitted actor is audited, and the reverser's own retry is not`() {
        val tenant = fx.provisionTenant("replay-audit")
        val second = secondReverser(tenant)
        val original = fx.postOriginal(tenant)
        val first = reverse(tenant, tenant.checker, original.journalEntryId, "Duplicate deposit")

        val own = reverse(tenant, tenant.checker, original.journalEntryId, "Lost response")
        assertEquals(first.copy(replayed = true), own)
        assertEquals(0, replayRows(tenant).size, "the reverser's own retry writes no row")

        val other = reverse(tenant, second, original.journalEntryId, "Saw it twice")

        assertEquals(first.copy(replayed = true), other, "the replay answers the original receipt")
        assertEquals(1, fx.reversalsOf(tenant, original.journalEntryId))
        val row = replayRows(tenant).single()
        assertEquals(second, row.actorUserId)
        assertEquals("SUCCESS", row.outcome)
        assertEquals("HIGH", row.severity)
        assertEquals("JOURNAL_ENTRY", row.entityType)
        assertEquals(original.journalEntryId, row.entityId)
        val metadata = requireNotNull(row.metadataJsonb).data()
        assertFact(metadata, "reversalJournalEntryId", first.journalEntryId.toString())
        assertFact(metadata, "reversalEntryNumber", first.journalReference)
        assertFact(metadata, "reasonLength", "12")
        assertEquals(
            1,
            auditRows(tenant, AccountingAuditActions.JOURNAL_REVERSE).size,
            "the reversal's own row is still the only journal.reverse row",
        )
        AccountingAuditScan.assertCarriesNoFreeText(dsl, tenant.organisationId, "Saw it twice")
    }

    @Test
    fun `the replay's audit row rolls back with the caller's transaction`() {
        val tenant = fx.provisionTenant("replay-audit-rollback")
        val second = secondReverser(tenant)
        val original = fx.postOriginal(tenant)
        reverse(tenant, tenant.checker, original.journalEntryId, "Duplicate deposit")

        fx.inContext(tenant, second) {
            postings.execute("An abandoned replay") {
                reversals.reverse(fx.command(tenant, original.journalEntryId, reason = "Abandon"))
                TransactionAspectSupport.currentTransactionStatus().setRollbackOnly()
            }
        }

        assertEquals(0, replayRows(tenant).size, "the abandoned replay left no row")
    }

    /** A second member holding `journal.reverse`, who neither posted nor reversed anything. */
    private fun secondReverser(tenant: JournalReversalFixture.Tenant): UUID =
        fx.newChecker("replay-${uuidV7()}").also {
            tenants.grantTenantPermissionsWithViews(
                tenant.organisationId,
                it,
                AccountingPermissions.JOURNAL_REVERSE,
                AccountingPermissions.JOURNAL_VIEW,
            )
        }

    private fun reverse(
        tenant: JournalReversalFixture.Tenant,
        actor: UUID,
        journalEntryId: UUID,
        reason: String,
    ) = fx.inContext(tenant, actor) {
        postingService.reverse(fx.command(tenant, journalEntryId, reason = reason))
    }

    /** [metadata] holds [key] with [value], as a JSON string or number. */
    private fun assertFact(
        metadata: String,
        key: String,
        value: String,
    ) = assertTrue(
        Regex("\"$key\":\\s*\"?${Regex.escape(value)}\"?[,}]").containsMatchIn(metadata),
        "$key=$value in $metadata",
    )

    private fun replayRows(tenant: JournalReversalFixture.Tenant) =
        auditRows(tenant, AccountingAuditActions.JOURNAL_REVERSE_REPLAYED)

    private fun auditRows(
        tenant: JournalReversalFixture.Tenant,
        action: String,
    ) = dsl
        .selectFrom(AUDIT_EVENT)
        .where(AUDIT_EVENT.ORGANISATION_ID.eq(tenant.organisationId))
        .and(AUDIT_EVENT.ACTION.eq(action))
        .fetch()
}

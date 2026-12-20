package com.finaxis.platform.regulatory.application.packs

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.PackDraft
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The evidence a pack version's acts leave (#509, decisions M, N and O): the audit rows and the
 * transition log hold no citation, parameter value, reason or summary (the digest is legal in a
 * submit's log metadata, so it is scanned in the audit rows only), the configuration change rows of
 * a version name the platform, the module and the approver, and an approval that finds its content
 * changed writes nothing (its audit row is `DENIED`, the version stays `PENDING_APPROVAL`, and a
 * predecessor is neither superseded nor given a change row).
 *
 * Market `XH`, effective from 2047 (decision P). The market's current date is the clock's, so no
 * business date is moved: a test that moves one would change every other test of the market.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PackVersionChangeRowIntegrationTests(
    private val proposals: PackVersionProposalService,
    private val decisions: PackVersionDecisionService,
    private val versions: RegulatoryPackVersionStore,
    private val transitionLog: RegulatoryPackVersionTransitionLog,
    organisations: OrganisationProvisioningService,
    database: IsolatedPostgresDatabase,
) {
    private val dsl: DSLContext = database.ownerDsl
    private val tenants = TenantAdminOrganisationFixture(organisations, dsl)
    private val schema = RegulatorySchemaFixture(dsl, dsl)

    @Test
    fun `no citation, value, reason or summary reaches an audit row or a transition log`() {
        val tag = counter.incrementAndGet()
        val citation = "CITE-XH-$tag"
        val reason = "REASON-XH-$tag"
        val value = VALUE_BASE + tag
        val packId = pack(tag)
        val maker = tenants.createPlatformOperator("maker-leak-$tag")
        val checker = tenants.createPlatformOperator("checker-leak-$tag")

        val marked = parameters(value, citation)
        val draft =
            withRequestContext {
                proposals.propose(
                    ProposePackVersionCommand(maker, packId, FIRST_FROM, SUMMARY, marked),
                )
            }
        withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, draft.id)) }
        withRequestContext {
            decisions.returnToDraft(ReturnPackVersionCommand(checker, draft.id, reason))
        }
        withRequestContext { proposals.amend(AmendPackVersionCommand(maker, draft.id, marked)) }
        withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, draft.id)) }
        withRequestContext { decisions.approve(ApprovePackVersionCommand(checker, draft.id)) }
        val digest =
            dsl
                .fetchSingle(
                    "SELECT content_digest FROM public.regulatory_pack_version WHERE id = ?",
                    draft.id,
                ).get("content_digest", String::class.java)

        val auditSecrets = listOf(citation, reason, value.toString(), SUMMARY, digest)
        val auditText =
            dsl
                .fetch(
                    "SELECT reason, metadata_jsonb::text AS metadata FROM public.audit_event " +
                        "WHERE entity_id = ? OR metadata_jsonb ->> 'packId' = ?",
                    draft.id,
                    packId.toString(),
                ).flatMap {
                    listOf(
                        it.get("reason", String::class.java),
                        it.get("metadata", String::class.java),
                    )
                }.filterNotNull()
        assertTrue(auditText.isNotEmpty(), "the acts wrote audit rows")
        for (secret in auditSecrets) {
            assertFalse(auditText.any { it.contains(secret) }, "an audit row holds $secret")
        }

        val logSecrets = listOf(citation, reason, value.toString())
        val logMetadata = transitionLog.listForVersion(draft.id).map { it.metadataJson }
        for (secret in logSecrets) {
            assertFalse(logMetadata.any { it.contains(secret) }, "a log row holds $secret")
        }
    }

    @Test
    fun `an approval writes the platform's change rows, with the approver and the cited value`() {
        val tag = counter.incrementAndGet()
        val citation = "CITE-XH-$tag"
        val value = VALUE_BASE + tag
        val packId = pack(tag)
        val maker = tenants.createPlatformOperator("maker-change-$tag")
        val checker = tenants.createPlatformOperator("checker-change-$tag")

        val draft =
            withRequestContext {
                proposals.propose(
                    ProposePackVersionCommand(
                        maker,
                        packId,
                        FIRST_FROM,
                        SUMMARY,
                        parameters(value, citation),
                    ),
                )
            }
        withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, draft.id)) }
        withRequestContext { decisions.approve(ApprovePackVersionCommand(checker, draft.id)) }

        val rows = changeRows(draft.id)
        assertTrue(rows.isNotEmpty(), "the acts wrote change rows")
        assertTrue(rows.all { it.organisationId == PlatformOrganisation.ID }, "PLATFORM only")
        assertTrue(rows.all { it.module == MODULE }, "module $MODULE only")
        assertTrue(rows.any { it.approvedBy == checker }, "the approval is on a change row")

        val minimumCapital = rows.filter { it.column == MIN_CAPITAL_KEY }
        assertTrue(minimumCapital.any { it.approvedBy == checker }, "the approver is on the value")
        val expected =
            MAPPER.readTree(
                """{"value_type":"MONEY","value":{"amount":"$value","currency":"TZS"},""" +
                    """"source_citation":"$citation"}""",
            )
        for (row in minimumCapital) {
            assertEquals(expected, MAPPER.readTree(row.newValue), "the cited value of ${row.table}")
        }
    }

    @Test
    fun `a changed content refuses the approval and leaves the predecessor unchanged`() {
        val tag = counter.incrementAndGet()
        val packId = pack(tag)
        val maker = tenants.createPlatformOperator("maker-atomic-$tag")
        val checker = tenants.createPlatformOperator("checker-atomic-$tag")

        val first = proposeAndSubmit(maker, packId, FIRST_FROM)
        withRequestContext { decisions.approve(ApprovePackVersionCommand(checker, first.id)) }
        val second = proposeAndSubmit(maker, packId, SECOND_FROM)
        dsl.execute(
            "UPDATE public.regulatory_pack_version SET content_digest = ? WHERE id = ?",
            OTHER_DIGEST,
            second.id,
        )
        val firstChangesBefore = changeRows(first.id).size
        val secondChangesBefore = changeRows(second.id).size

        val refusal =
            assertFailsWith<ApplicationException> {
                withRequestContext {
                    decisions.approve(ApprovePackVersionCommand(checker, second.id))
                }
            }
        assertEquals(RegulatoryPackVersionErrors.CONTENT_MISMATCH, refusal.code)

        assertEquals(
            RegulatoryPackVersionStatus.PENDING_APPROVAL,
            checkNotNull(versions.findById(second.id)).status,
        )
        val predecessor = checkNotNull(versions.findById(first.id))
        assertEquals(RegulatoryPackVersionStatus.APPROVED, predecessor.status)
        assertNull(predecessor.effectiveTo, "the predecessor was not closed")
        assertEquals(firstChangesBefore, changeRows(first.id).size, "no predecessor change row")
        assertEquals(secondChangesBefore, changeRows(second.id).size, "no approval change row")
        assertTrue(
            transitionLog.listForVersion(first.id).none { it.statusTo == "SUPERSEDED" },
            "no SUPERSEDE log row was written",
        )
        assertTrue(
            transitionLog.listForVersion(second.id).none { it.statusTo == "APPROVED" },
            "no APPROVE log row was written",
        )
        val outcomes =
            PackVersionTestSupport
                .auditRows(dsl, APPROVE_ACTION, second.id)
                .map { it.get("outcome", String::class.java) }
        assertEquals(listOf("DENIED"), outcomes, "the refusal is the only approve row")
    }

    /** A pack of [tag] in the market, one of its own (`RC<tag>`, `TIER3A`). */
    private fun pack(tag: Int): UUID =
        schema.insertPackRow(
            PackDraft(marketCode = MARKET, regulator = "RC$tag", licenceClass = TIER3A),
        )

    /** A version proposed for [from] and submitted, as the maker. */
    private fun proposeAndSubmit(
        maker: UUID,
        packId: UUID,
        from: LocalDate,
    ): RegulatoryPackVersion {
        val draft =
            withRequestContext {
                proposals.propose(
                    ProposePackVersionCommand(
                        maker,
                        packId,
                        from,
                        SUMMARY,
                        PackVersionTestSupport.everyClassSet(TIER3A),
                    ),
                )
            }
        return withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, draft.id)) }
    }

    /** Every configuration change row of [versionId], read as the owner, oldest first. */
    private fun changeRows(versionId: UUID): List<ChangeRow> =
        dsl
            .fetch(
                "SELECT organisation_id, module, table_affected, column_affected, approved_by, " +
                    "new_value::text AS new_value FROM public.configuration_change " +
                    "WHERE entity_id = ? ORDER BY occurred_at, id",
                versionId,
            ).map {
                ChangeRow(
                    organisationId = it.get("organisation_id", UUID::class.java),
                    module = it.get("module", String::class.java),
                    table = it.get("table_affected", String::class.java),
                    column = it.get("column_affected", String::class.java),
                    approvedBy = it.get("approved_by", UUID::class.java),
                    newValue = it.get("new_value", String::class.java),
                )
            }

    /**
     * The TIER3A set with the minimum core capital replaced by [value], cited by [citation], so a
     * test can look for both strings afterwards.
     */
    private fun parameters(
        value: Long,
        citation: String,
    ): List<ProposedParameter> =
        PackVersionTestSupport.everyClassSet(TIER3A).map { parameter ->
            if (parameter.parameterKey == MIN_CAPITAL_KEY) {
                parameter.copy(
                    valueJson = "{\"amount\": \"$value\", \"currency\": \"TZS\"}",
                    sourceCitation = citation,
                )
            } else {
                parameter
            }
        }

    /** One configuration change row of a version, as the owner reads it. */
    private data class ChangeRow(
        val organisationId: UUID,
        val module: String,
        val table: String,
        val column: String,
        val approvedBy: UUID?,
        val newValue: String,
    )

    private companion object {
        const val MARKET = "XH"
        const val TIER3A = "TIER3A"
        const val MODULE = "regulatory"
        const val MIN_CAPITAL_KEY = "min_core_capital_amount"
        const val SUMMARY = "Change row summary"
        const val APPROVE_ACTION = "regulatory_pack_version.approve"
        const val OTHER_DIGEST = "3333333333333333333333333333333333333333333333333333333333333333"

        /** Distinctive: no other number in the audit or log text can contain it. */
        const val VALUE_BASE = 987_654_321L
        val FIRST_FROM: LocalDate = LocalDate.of(2047, 1, 1)
        val SECOND_FROM: LocalDate = LocalDate.of(2047, 6, 1)
        val MAPPER = ObjectMapper()
        val counter = AtomicInteger()
    }
}

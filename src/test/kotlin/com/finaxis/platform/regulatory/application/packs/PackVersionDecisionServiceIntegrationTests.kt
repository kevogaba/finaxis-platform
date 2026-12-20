package com.finaxis.platform.regulatory.application.packs

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.application.ConflictException
import com.finaxis.platform.common.application.ForbiddenOperationException
import com.finaxis.platform.common.application.InvalidOperationException
import com.finaxis.platform.common.context.PlatformOrganisation
import com.finaxis.platform.common.persistence.SystemActor
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK
import com.finaxis.platform.jooq.tables.references.REGULATORY_PACK_VERSION
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.application.catalog.CatalogueSamples
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.domain.RegulatoryLicenceClasses
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.APPROVED
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.CANCELLED
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.DRAFT
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.PENDING_APPROVAL
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.REJECTED
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.SUPERSEDED
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.PackDraft
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.VersionRow
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import java.time.LocalDate
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The checker's acts on a pack version (#509, the decision service): return, reject and approve,
 * with approval's supersession of the predecessor. Each act writes its transition-log row, its
 * audit row (`HIGH`, no value) and its change rows (values) in one transaction; each refusal is
 * a named 403, 409 or 422, and a refusal of an identity rule is audited `DENIED`.
 *
 * Maker and checker are two platform operators. Market `XD`, years 2044 (decision P), licence
 * classes `P5D` plus a counter; the money test alone uses the known `TIER3A` class under its own
 * regulator, `R5D`, so the identity uniqueness holds.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PackVersionDecisionServiceIntegrationTests(
    private val proposals: PackVersionProposalService,
    private val decisions: PackVersionDecisionService,
    private val versions: RegulatoryPackVersionStore,
    private val transitionLog: RegulatoryPackVersionTransitionLog,
    organisations: OrganisationProvisioningService,
    database: IsolatedPostgresDatabase,
) {
    /**
     * The owner's connection: the reads, the planted rows and the operators of this class. The
     * application role's grants are not under test here (the database tests pin them).
     */
    private val dsl: DSLContext = database.ownerDsl
    private val tenants = TenantAdminOrganisationFixture(organisations, dsl)
    private val schema = RegulatorySchemaFixture(dsl, dsl)

    @Test
    fun `approve of a first version sets APPROVED and writes its rows and a HIGH audit row`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-first")
        val checker = tenants.createPlatformOperator("checker-first")
        val set = PackVersionTestSupport.everyClassSet(pack.licenceClass)
        val pending = proposeAndSubmit(maker, pack, JAN, set)

        val approved =
            withRequestContext {
                decisions.approve(ApprovePackVersionCommand(checker, pending.id))
            }

        assertEquals(APPROVED, approved.status)
        assertEquals(checker, approved.approvedBy)
        assertNotNull(approved.approvedAt)
        assertNull(approved.effectiveTo)
        val last = transitionLog.listForVersion(pending.id).last()
        assertEquals("APPROVE", last.transitionName)
        assertEquals(setOf(CONTENT_DIGEST, PARAMETER_REVISION), keysOf(last.metadataJson))
        val lastMetadata = metadata(last.metadataJson)
        assertEquals(checkNotNull(pending.contentDigest), lastMetadata[CONTENT_DIGEST].asText())
        assertEquals(pending.parameterRevision, lastMetadata[PARAMETER_REVISION].asInt())
        val audit = PackVersionTestSupport.auditRows(dsl, APPROVE_ACTION, pending.id).single()
        assertEquals("SUCCESS", audit.get("outcome", String::class.java))
        assertEquals("HIGH", audit.get("severity", String::class.java))
        assertEquals(PlatformOrganisation.ID, audit.get("organisation_id", UUID::class.java))
        assertEquals(
            LIFECYCLE_KEYS + setOf(PACK_ID, PARAMETER_REVISION),
            keysOf(audit.get("metadata", String::class.java)),
        )
        val approvedRows = changes(pending.id).filter { it.approvedBy == checker }
        assertTrue(approvedRows.contains(ChangeRecord(TABLE_VERSION, "status", "MODIFY", checker)))
        val parameterRows = approvedRows.filter { it.table == TABLE_PARAMETER }
        assertEquals(set.map { it.parameterKey }.sorted(), parameterRows.map { it.column }.sorted())
        assertTrue(parameterRows.all { it.kind == "ADD" })
    }

    @Test
    fun `approve of version 2 supersedes version 1 the day before and writes only its own diff`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-supersede")
        val checker = tenants.createPlatformOperator("checker-supersede")
        val first = approvedVersion(maker, checker, pack, JAN)
        val set = PackVersionTestSupport.everyClassSet(pack.licenceClass)
        val changedKey = set.first().parameterKey
        val changed = set.mapIndexed { i, p -> if (i == 0) p.copy(sourceCitation = CHANGED) else p }
        val second = proposeAndSubmit(maker, pack, JUNE, changed)

        val approved =
            withRequestContext { decisions.approve(ApprovePackVersionCommand(checker, second.id)) }

        val superseded = checkNotNull(versions.findById(first.id))
        assertEquals(SUPERSEDED, superseded.status)
        assertEquals(JUNE.minusDays(1), superseded.effectiveTo)
        assertEquals(checker, superseded.approvedBy)
        val closing = transitionLog.listForVersion(first.id).last()
        assertEquals("SUPERSEDE", closing.transitionName)
        assertEquals(setOf(SUPERSEDED_BY), keysOf(closing.metadataJson))
        assertEquals(approved.id.toString(), metadata(closing.metadataJson)[SUPERSEDED_BY].asText())
        val opening = transitionLog.listForVersion(second.id).last()
        assertEquals(
            setOf(CONTENT_DIGEST, PARAMETER_REVISION, SUPERSEDED_VERSION),
            keysOf(opening.metadataJson),
        )
        val openingMetadata = metadata(opening.metadataJson)
        assertEquals(first.id.toString(), openingMetadata[SUPERSEDED_VERSION].asText())
        assertEquals(second.parameterRevision, openingMetadata[PARAMETER_REVISION].asInt())
        val supersedeAudit = PackVersionTestSupport.auditRows(dsl, SUPERSEDE_ACTION, first.id)
        assertEquals(listOf("HIGH"), supersedeAudit.map { it.get("severity", String::class.java) })
        val approveAudit = PackVersionTestSupport.auditRows(dsl, APPROVE_ACTION, second.id).single()
        assertEquals("HIGH", approveAudit.get("severity", String::class.java))
        assertEquals(
            LIFECYCLE_KEYS + setOf(PACK_ID, PARAMETER_REVISION, SUPERSEDED_VERSION),
            keysOf(approveAudit.get("metadata", String::class.java)),
        )
        val parameterDiff =
            changes(second.id).filter { it.table == TABLE_PARAMETER && it.approvedBy == checker }
        assertEquals(
            listOf(ChangeRecord(TABLE_PARAMETER, changedKey, "MODIFY", checker)),
            parameterDiff,
        )
    }

    @Test
    fun `three successive approvals leave contiguous non-overlapping windows`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-chain")
        val checker = tenants.createPlatformOperator("checker-chain")
        val windows = listOf(JAN, JUNE, SEPT).map { approvedVersion(maker, checker, pack, it) }

        val current = windows.map { checkNotNull(versions.findById(it.id)) }
        for ((previous, next) in current.zipWithNext()) {
            assertEquals(checkNotNull(previous.effectiveTo).plusDays(1), next.effectiveFrom)
            assertEquals(SUPERSEDED, previous.status)
        }
        assertEquals(APPROVED, current.last().status)
        assertNull(current.last().effectiveTo)
    }

    @Test
    fun `approve refuses the author and the refusal is audited DENIED`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-author")
        val pending = proposeAndSubmit(maker, pack, JAN)

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    decisions.approve(ApprovePackVersionCommand(maker, pending.id))
                }
            }

        assertEquals(RegulatoryPackVersionErrors.CHECKER_IS_AUTHOR, refusal.code)
        assertDenied(APPROVE_ACTION, pending.id, RegulatoryPackVersionErrors.CHECKER_IS_AUTHOR)
        assertEquals(PENDING_APPROVAL, checkNotNull(versions.findById(pending.id)).status)
    }

    @Test
    fun `approve refuses the submitter and the refusal is audited DENIED`() {
        val pack = freshPack()
        val submitter = tenants.createPlatformOperator("submitter")
        val pending = plantPending(pack, JAN, submittedBy = submitter)

        val refusal =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    decisions.approve(ApprovePackVersionCommand(submitter, pending))
                }
            }

        assertEquals(RegulatoryPackVersionErrors.CHECKER_IS_SUBMITTER, refusal.code)
        assertDenied(APPROVE_ACTION, pending, RegulatoryPackVersionErrors.CHECKER_IS_SUBMITTER)
    }

    @Test
    fun `approve and return refuse a system actor, audited DENIED`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-system")
        val pending = proposeAndSubmit(maker, pack, JAN)

        val approveRefusal =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    decisions.approve(ApprovePackVersionCommand(SystemActor.ID, pending.id))
                }
            }
        assertEquals(RegulatoryPackVersionErrors.SYSTEM_ACTOR, approveRefusal.code)
        assertDenied(APPROVE_ACTION, pending.id, RegulatoryPackVersionErrors.SYSTEM_ACTOR)

        val returnRefusal =
            assertFailsWith<ForbiddenOperationException> {
                withRequestContext {
                    decisions.returnToDraft(
                        ReturnPackVersionCommand(SystemActor.ID, pending.id, REASON),
                    )
                }
            }
        assertEquals(RegulatoryPackVersionErrors.SYSTEM_ACTOR, returnRefusal.code)
        assertDenied(RETURN_ACTION, pending.id, RegulatoryPackVersionErrors.SYSTEM_ACTOR)
    }

    @Test
    fun `approve refuses a content digest that no longer matches, audited DENIED`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-digest")
        val checker = tenants.createPlatformOperator("checker-digest")
        val pending = proposeAndSubmit(maker, pack, JAN)
        dsl
            .update(REGULATORY_PACK_VERSION)
            .set(REGULATORY_PACK_VERSION.CONTENT_DIGEST, DIGEST)
            .where(REGULATORY_PACK_VERSION.ID.eq(pending.id))
            .execute()

        val refusal =
            assertFailsWith<ConflictException> {
                withRequestContext {
                    decisions.approve(ApprovePackVersionCommand(checker, pending.id))
                }
            }

        assertEquals(RegulatoryPackVersionErrors.CONTENT_MISMATCH, refusal.code)
        assertDenied(APPROVE_ACTION, pending.id, RegulatoryPackVersionErrors.CONTENT_MISMATCH)
        assertEquals(PENDING_APPROVAL, checkNotNull(versions.findById(pending.id)).status)
    }

    @Test
    fun `approve refuses an effective date the market has since passed`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-past")
        val checker = tenants.createPlatformOperator("checker-past")
        val pending = proposeAndSubmit(maker, pack, JAN)

        PackVersionTestSupport.withBusinessDate(tenants, dsl, pack.id, JAN.plusDays(1)) {
            val refusal =
                assertFailsWith<InvalidOperationException> {
                    withRequestContext {
                        decisions.approve(ApprovePackVersionCommand(checker, pending.id))
                    }
                }
            assertEquals(RegulatoryPackVersionErrors.EFFECTIVE_FROM_NOT_FUTURE, refusal.code)
        }
    }

    @Test
    fun `approve refuses a start not after the predecessor's`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-order")
        val checker = tenants.createPlatformOperator("checker-order")
        val pending = proposeAndSubmit(maker, pack, MARCH)
        schema.insertVersion(
            pack.id,
            VersionRow(versionNumber = 2, effectiveFrom = SEPT).asStatus(APPROVED),
        )

        val refusal =
            assertFailsWith<InvalidOperationException> {
                withRequestContext {
                    decisions.approve(ApprovePackVersionCommand(checker, pending.id))
                }
            }

        assertEquals(RegulatoryPackVersionErrors.STARTS_BEFORE_PREDECESSOR, refusal.code)
        assertEquals(PENDING_APPROVAL, checkNotNull(versions.findById(pending.id)).status)
    }

    @Test
    fun `approve refuses a gap left by a closed predecessor`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-gap")
        val checker = tenants.createPlatformOperator("checker-gap")
        schema.insertVersion(
            pack.id,
            VersionRow(
                versionNumber = 1,
                effectiveFrom = JAN,
                effectiveTo = FEB_END,
            ).asStatus(APPROVED),
        )
        val pending = proposeAndSubmit(maker, pack, MARCH)

        val refusal =
            assertFailsWith<ConflictException> {
                withRequestContext {
                    decisions.approve(ApprovePackVersionCommand(checker, pending.id))
                }
            }

        assertEquals(RegulatoryPackVersionErrors.NOT_CONTIGUOUS, refusal.code)
        assertEquals(PENDING_APPROVAL, checkNotNull(versions.findById(pending.id)).status)
    }

    @Test
    fun `a retired pack refuses approve, and still lets its pending version be rejected`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-retired")
        val checker = tenants.createPlatformOperator("checker-retired")
        val pending = proposeAndSubmit(maker, pack, JAN)
        retire(pack.id)

        assertEquals(
            RegulatoryPackVersionErrors.PACK_RETIRED,
            refuse<ConflictException> {
                decisions.approve(ApprovePackVersionCommand(checker, pending.id))
            },
        )
        assertEquals(PENDING_APPROVAL, checkNotNull(versions.findById(pending.id)).status)

        val rejected =
            withRequestContext {
                decisions.reject(RejectPackVersionCommand(checker, pending.id, REJECT_REASON))
            }
        assertEquals(REJECTED, rejected.status)
        assertEquals(REJECT_REASON, rejected.statusReason)
    }

    @Test
    fun `a retired pack still lets its pending version be returned to its author`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-retired-return")
        val checker = tenants.createPlatformOperator("checker-retired-return")
        val pending = proposeAndSubmit(maker, pack, JAN)
        retire(pack.id)

        val returned =
            withRequestContext {
                decisions.returnToDraft(ReturnPackVersionCommand(checker, pending.id, REASON))
            }

        assertEquals(DRAFT, returned.status)
        assertEquals(REASON, returned.statusReason)
        assertNull(returned.contentDigest)
    }

    /** Retires [packId] as the owner would, by a planted status (no service retires a pack). */
    private fun retire(packId: UUID) {
        dsl
            .update(REGULATORY_PACK)
            .set(REGULATORY_PACK.STATUS, "RETIRED")
            .where(REGULATORY_PACK.ID.eq(packId))
            .execute()
    }

    @Test
    fun `a money value's stored jsonb form is canonicalised before its digest is re-proved`() {
        val pack =
            schema.insertPackRow(
                PackDraft(
                    marketCode = MARKET,
                    regulator = MONEY_REGULATOR,
                    licenceClass = RegulatoryLicenceClasses.TIER3A,
                    name = "Money pack",
                ),
            )
        val maker = tenants.createPlatformOperator("maker-money")
        val checker = tenants.createPlatformOperator("checker-money")
        val set = CatalogueSamples.validVersion(RegulatoryLicenceClasses.TIER3A)
        val packRef =
            PackRef(pack, RegulatoryLicenceClasses.TIER3A, "$MARKET-$MONEY_REGULATOR-TIER3A")
        val pending = proposeAndSubmit(maker, packRef, JAN, set)
        val stored =
            dsl
                .fetchSingle(
                    "SELECT value::text AS text FROM public.regulatory_parameter " +
                        "WHERE pack_version_id = ? AND parameter_key = 'min_core_capital_amount'",
                    pending.id,
                ).get("text", String::class.java)
        assertEquals(
            MONEY_STORED,
            stored,
            "jsonb stores the money value with spaces, so its text differs from the canonical form",
        )

        val approved =
            withRequestContext { decisions.approve(ApprovePackVersionCommand(checker, pending.id)) }

        assertEquals(APPROVED, approved.status)
        assertEquals(pending.contentDigest, approved.contentDigest)
    }

    @Test
    fun `return clears the digest, and the next approval uses the re-submitted one`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-return")
        val checker = tenants.createPlatformOperator("checker-return")
        val set = PackVersionTestSupport.everyClassSet(pack.licenceClass)
        val pending = proposeAndSubmit(maker, pack, JAN, set)
        val firstDigest = checkNotNull(pending.contentDigest)

        val returned =
            withRequestContext {
                decisions.returnToDraft(ReturnPackVersionCommand(checker, pending.id, REASON))
            }

        assertEquals(DRAFT, returned.status)
        assertEquals(REASON, returned.statusReason)
        assertNull(returned.contentDigest)
        assertNull(returned.submittedBy)
        assertEquals("RETURN", transitionLog.listForVersion(pending.id).last().transitionName)
        val audit = PackVersionTestSupport.auditRows(dsl, RETURN_ACTION, pending.id).single()
        assertEquals("HIGH", audit.get("severity", String::class.java))
        assertTrue(
            changes(
                pending.id,
            ).contains(ChangeRecord(TABLE_VERSION, "content_digest", "MODIFY", null)),
        )

        val changed = set.mapIndexed { i, p -> if (i == 0) p.copy(sourceCitation = CHANGED) else p }
        withRequestContext { proposals.amend(AmendPackVersionCommand(maker, pending.id, changed)) }
        val resubmitted =
            withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, pending.id)) }
        val secondDigest = checkNotNull(resubmitted.contentDigest)
        assertNotEquals(firstDigest, secondDigest)

        val approved =
            withRequestContext { decisions.approve(ApprovePackVersionCommand(checker, pending.id)) }

        assertEquals(secondDigest, approved.contentDigest)
    }

    @Test
    fun `supersede skips effective_to when the predecessor already ends the day before`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-same-end")
        val checker = tenants.createPlatformOperator("checker-same-end")
        val predecessor =
            schema.insertVersion(
                pack.id,
                VersionRow(
                    versionNumber = 1,
                    effectiveFrom = JAN,
                    effectiveTo = JUNE.minusDays(1),
                ).asStatus(APPROVED),
            )
        val pending = proposeAndSubmit(maker, pack, JUNE)

        withRequestContext { decisions.approve(ApprovePackVersionCommand(checker, pending.id)) }

        val superseded = checkNotNull(versions.findById(predecessor))
        assertEquals(SUPERSEDED, superseded.status)
        assertEquals(JUNE.minusDays(1), superseded.effectiveTo)
        assertEquals(
            listOf(ChangeRecord(TABLE_VERSION, "status", "MODIFY", checker)),
            changes(predecessor).filter { it.approvedBy == checker },
        )
    }

    @Test
    fun `reject is terminal and keeps its reason`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-reject")
        val checker = tenants.createPlatformOperator("checker-reject")
        val pending = proposeAndSubmit(maker, pack, JAN)

        val rejected =
            withRequestContext {
                decisions.reject(RejectPackVersionCommand(checker, pending.id, REJECT_REASON))
            }

        assertEquals(REJECTED, rejected.status)
        assertEquals(REJECT_REASON, rejected.statusReason)
        assertEquals("REJECT", transitionLog.listForVersion(pending.id).last().transitionName)
        assertEquals(
            listOf("HIGH"),
            PackVersionTestSupport.auditRows(dsl, REJECT_ACTION, pending.id).map {
                it.get("severity", String::class.java)
            },
        )
        assertEquals(
            RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED,
            refuse<ConflictException> {
                decisions.approve(ApprovePackVersionCommand(checker, pending.id))
            },
        )
        assertEquals(
            RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED,
            refuse<ConflictException> {
                decisions.reject(RejectPackVersionCommand(checker, pending.id, REJECT_REASON))
            },
        )
    }

    @Test
    fun `the decision acts are refused from every state but PENDING_APPROVAL`() {
        val checker = tenants.createPlatformOperator("checker-matrix")
        for (state in listOf(DRAFT, APPROVED, SUPERSEDED, REJECTED, CANCELLED)) {
            val pack = freshPack()
            val version =
                schema.insertVersion(
                    pack.id,
                    VersionRow(effectiveFrom = JAN).asStatus(state),
                )
            val before = transitionLog.listForVersion(version).size
            val refusals =
                listOf<() -> Any>(
                    { decisions.approve(ApprovePackVersionCommand(checker, version)) },
                    {
                        decisions.returnToDraft(ReturnPackVersionCommand(checker, version, REASON))
                    },
                    { decisions.reject(RejectPackVersionCommand(checker, version, REASON)) },
                ).map { act ->
                    refuse<ConflictException> { act() }
                }
            assertEquals(
                listOf(RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED),
                refusals.distinct(),
                state.name,
            )
            assertEquals(state, checkNotNull(versions.findById(version)).status)
            assertEquals(before, transitionLog.listForVersion(version).size)
        }
    }

    @Test
    fun `two concurrent approvals of one version give one approval and a 409, never a 500`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-race")
        val first =
            approvedVersion(maker, tenants.createPlatformOperator("checker-first-race"), pack, JAN)
        val pending = proposeAndSubmit(maker, pack, JUNE)
        val checkers =
            listOf(
                tenants.createPlatformOperator("racer-a"),
                tenants.createPlatformOperator("racer-b"),
            )
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(checkers.size)
        val outcomes =
            try {
                val futures =
                    checkers.map { checker ->
                        pool.submit(
                            Callable {
                                start.await()
                                runCatching {
                                    withRequestContext {
                                        decisions.approve(
                                            ApprovePackVersionCommand(checker, pending.id),
                                        )
                                    }
                                }
                            },
                        )
                    }
                start.countDown()
                futures.map { it.get(RACE_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        assertEquals(1, outcomes.count { it.isSuccess })
        val failure = checkNotNull(outcomes.single { it.isFailure }.exceptionOrNull())
        val conflict = assertIs<ConflictException>(failure)
        assertTrue(
            conflict.code == RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED ||
                conflict.code == RegulatoryPackVersionErrors.STALE,
            conflict.code,
        )
        val isApprove: (RegulatoryPackVersionTransitionLogEntry) -> Boolean = {
            it.transitionName == "APPROVE"
        }
        val isSupersede: (RegulatoryPackVersionTransitionLogEntry) -> Boolean = {
            it.transitionName == "SUPERSEDE"
        }
        assertEquals(1, transitionLog.listForVersion(pending.id).count(isApprove))
        assertEquals(1, transitionLog.listForVersion(first.id).count(isSupersede))
    }

    /** Proposes [set] at [effectiveFrom] and submits it: the maker's two acts. */
    private fun proposeAndSubmit(
        maker: UUID,
        pack: PackRef,
        effectiveFrom: LocalDate,
        set: List<ProposedParameter> = PackVersionTestSupport.everyClassSet(pack.licenceClass),
    ): RegulatoryPackVersion {
        val draft =
            withRequestContext {
                proposals.propose(
                    ProposePackVersionCommand(maker, pack.id, effectiveFrom, "Summary", set),
                )
            }
        return withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, draft.id)) }
    }

    /** Proposes, submits and approves a version of [pack] from [effectiveFrom]. */
    private fun approvedVersion(
        maker: UUID,
        checker: UUID,
        pack: PackRef,
        effectiveFrom: LocalDate,
    ): RegulatoryPackVersion {
        val pending = proposeAndSubmit(maker, pack, effectiveFrom)
        return withRequestContext {
            decisions.approve(
                ApprovePackVersionCommand(checker, pending.id),
            )
        }
    }

    /**
     * Plants a `PENDING_APPROVAL` version whose submitter is [submittedBy], as the owner would: the
     * service can never make the checker the submitter, so only a planted row reaches that refusal.
     */
    private fun plantPending(
        pack: PackRef,
        effectiveFrom: LocalDate,
        submittedBy: UUID,
    ): UUID =
        schema.insertVersion(
            pack.id,
            VersionRow(effectiveFrom = effectiveFrom)
                .asStatus(PENDING_APPROVAL)
                .copy(submittedBy = submittedBy),
        )

    /** Runs [act], which must refuse with [E], and returns the refusal's code. */
    private inline fun <reified E : Exception> refuse(act: () -> Any): String {
        val refusal = assertFailsWith<E>(block = { act() })
        return (refusal as ApplicationException).code
    }

    private fun assertDenied(
        action: String,
        versionId: UUID,
        code: String,
    ) {
        val denied =
            PackVersionTestSupport.auditRows(dsl, action, versionId).filter {
                it.get("outcome", String::class.java) == "DENIED"
            }
        assertEquals(listOf(code), denied.map { it.get("reason", String::class.java) }, action)
    }

    /** The keys of a metadata document, read by parsing it (jsonb reorders text). */
    private fun keysOf(json: String): Set<String> = metadata(json).fieldNames().asSequence().toSet()

    private fun metadata(json: String): JsonNode = MAPPER.readTree(json)

    private fun changes(versionId: UUID): List<ChangeRecord> =
        PackVersionTestSupport.changeRecords(dsl, versionId)

    private fun freshPack(): PackRef {
        val licenceClass = "P5D" + counter.incrementAndGet()
        val id =
            schema.insertPackRow(
                PackDraft(marketCode = MARKET, regulator = REGULATOR, licenceClass = licenceClass),
            )
        return PackRef(id, licenceClass, "$MARKET-$REGULATOR-$licenceClass")
    }

    /** One pack, as the decision tests address it. */
    private data class PackRef(
        val id: UUID,
        val licenceClass: String,
        val packCode: String,
    )

    private companion object {
        const val MARKET = "XD"
        const val REGULATOR = "R509"
        const val MONEY_REGULATOR = "R5D"
        const val TABLE_VERSION = "regulatory_pack_version"
        const val TABLE_PARAMETER = "regulatory_parameter"
        const val APPROVE_ACTION = "regulatory_pack_version.approve"
        const val RETURN_ACTION = "regulatory_pack_version.return"
        const val REJECT_ACTION = "regulatory_pack_version.reject"
        const val SUPERSEDE_ACTION = "regulatory_pack_version.supersede"
        const val REASON = "Needs a citation"
        const val REJECT_REASON = "Not cited"
        const val CHANGED = "ADR 0060 D12 (amended)"
        val DIGEST: String = "a".repeat(64)
        const val MONEY_STORED = "{\"amount\": \"10000000\", \"currency\": \"TZS\"}"
        const val PACK_ID = "packId"
        const val PARAMETER_REVISION = "parameterRevision"
        const val CONTENT_DIGEST = "contentDigest"
        const val SUPERSEDED_VERSION = "supersededVersionId"
        const val SUPERSEDED_BY = "supersededBy"

        /**
         * The status keys the shared lifecycle audit command adds to every transition's metadata:
         * the statuses, never a value. A regulatory audit row holds these plus the act's own keys.
         */
        val LIFECYCLE_KEYS = setOf("from", "to")
        val MAPPER = ObjectMapper()
        const val RACE_TIMEOUT_SECONDS = 60L
        val JAN: LocalDate = LocalDate.of(2044, 1, 1)
        val FEB_END: LocalDate = LocalDate.of(2044, 2, 27)
        val MARCH: LocalDate = LocalDate.of(2044, 3, 1)
        val JUNE: LocalDate = LocalDate.of(2044, 6, 1)
        val SEPT: LocalDate = LocalDate.of(2044, 9, 1)
        val counter = AtomicInteger()
    }
}

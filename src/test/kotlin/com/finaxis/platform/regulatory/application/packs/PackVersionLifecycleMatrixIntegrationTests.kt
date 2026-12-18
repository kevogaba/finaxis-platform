package com.finaxis.platform.regulatory.application.packs

import com.fasterxml.jackson.databind.ObjectMapper
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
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
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The lifecycle matrix of a pack version (#509, the plan's Task 6): every edge the graph allows
 * and every edge it refuses, each act from each status it can meet. An allowed edge writes its
 * transition-log row, one `SUCCESS` audit row and its change rows; a refused edge is 409
 * `transition_not_allowed` (or the named 404 for an unknown version) and changes nothing.
 *
 * Market `XE`, years 2045 (decision P). Every pack has its own regulator (`RE<n>`) and the
 * `TIER3A` licence class. Versions in a terminal status are planted as the owner would; every
 * other status is reached through the services.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PackVersionLifecycleMatrixIntegrationTests(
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
    fun `an unknown version refuses every act with a named 404 and writes nothing`() {
        val maker = tenants.createPlatformOperator("maker-unknown")
        val checker = tenants.createPlatformOperator("checker-unknown")
        val unknown = uuidV7()
        val set = changed(freshPack())

        val refusals: List<() -> Any> =
            listOf(
                {
                    withRequestContext {
                        proposals.amend(AmendPackVersionCommand(maker, unknown, set))
                    }
                },
                {
                    withRequestContext {
                        proposals.submit(SubmitPackVersionCommand(maker, unknown))
                    }
                },
                { withRequestContext { proposals.withdraw(withdrawal(maker, unknown)) } },
                { returnTo(checker, unknown) },
                { rejectWith(checker, unknown) },
                { approve(checker, unknown) },
            )
        for (act in refusals) {
            assertEquals(RegulatoryPackVersionErrors.PACK_VERSION_NOT_FOUND, refuse(act))
        }
        assertNull(versions.findById(unknown))
        assertTrue(transitionLog.listForVersion(unknown).isEmpty())
    }

    @Test
    fun `propose creates a DRAFT at revision one, with its log, audit and change rows`() {
        val maker = tenants.createPlatformOperator("maker-propose")
        val pack = freshPack()

        val draft = proposal(maker, pack)

        assertEquals(DRAFT, draft.status)
        assertEquals(1, draft.parameterRevision)
        assertEdge(draft.id, "PROPOSE", DRAFT to DRAFT, PROPOSE_COLUMNS, changesBefore = 0)
    }

    @Test
    fun `a DRAFT amends in DRAFT, submits to PENDING_APPROVAL and withdraws to CANCELLED`() {
        val maker = tenants.createPlatformOperator("maker-draft")
        val checker = tenants.createPlatformOperator("checker-draft")
        val pack = freshPack()
        val draft = proposal(maker, pack)

        assertRefused(draft.id, RegulatoryPackVersionErrors.IN_PREPARATION) {
            proposal(maker, pack)
        }
        assertRefused(draft.id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
            returnTo(checker, draft.id)
        }
        assertRefused(draft.id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
            rejectWith(checker, draft.id)
        }
        assertRefused(draft.id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
            approve(checker, draft.id)
        }

        val amendBefore = changeCount(draft.id)
        val amended = amend(maker, pack, draft.id)
        assertEquals(DRAFT, amended.status)
        assertEquals(2, amended.parameterRevision)
        assertEdge(draft.id, "AMEND", DRAFT to DRAFT, setOf("parameter_revision"), amendBefore)

        val submitBefore = changeCount(draft.id)
        val submitted =
            withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, draft.id)) }
        assertEquals(PENDING_APPROVAL, submitted.status)
        assertEdge(
            draft.id,
            "SUBMIT",
            DRAFT to PENDING_APPROVAL,
            setOf("status", "content_digest"),
            submitBefore,
        )

        val withdrawable = freshPack()
        val other = proposal(maker, withdrawable)
        val withdrawBefore = changeCount(other.id)
        val withdrawn = withRequestContext { proposals.withdraw(withdrawal(maker, other.id)) }
        assertEquals(CANCELLED, withdrawn.status)
        assertEdge(other.id, "WITHDRAW", DRAFT to CANCELLED, setOf("status"), withdrawBefore)
    }

    @Test
    fun `a pending version returns, rejects or approves, and refuses the other acts`() {
        val maker = tenants.createPlatformOperator("maker-pending")
        val checker = tenants.createPlatformOperator("checker-pending")
        val packs = List(3) { freshPack() }
        val pendings = packs.map { pending(maker, it) }

        assertRefused(
            pendings[0].id,
            RegulatoryPackVersionErrors.IN_PREPARATION,
        ) {
            proposal(maker, packs[0])
        }
        assertRefused(pendings[0].id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
            amend(maker, packs[0], pendings[0].id)
        }
        assertRefused(pendings[0].id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
            withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, pendings[0].id)) }
        }
        assertRefused(pendings[0].id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
            withRequestContext { proposals.withdraw(withdrawal(maker, pendings[0].id)) }
        }

        val returnBefore = changeCount(pendings[0].id)
        val returned = returnTo(checker, pendings[0].id)
        assertEquals(DRAFT, returned.status)
        assertEdge(
            pendings[0].id,
            "RETURN",
            PENDING_APPROVAL to DRAFT,
            setOf("status", "content_digest"),
            returnBefore,
        )

        val rejectBefore = changeCount(pendings[1].id)
        val rejected = rejectWith(checker, pendings[1].id)
        assertEquals(REJECTED, rejected.status)
        assertEdge(
            pendings[1].id,
            "REJECT",
            PENDING_APPROVAL to REJECTED,
            setOf("status"),
            rejectBefore,
        )

        val approveBefore = changeCount(pendings[2].id)
        val approved = approve(checker, pendings[2].id)
        assertEquals(APPROVED, approved.status)
        assertEdge(
            pendings[2].id,
            "APPROVE",
            PENDING_APPROVAL to APPROVED,
            setOf("status"),
            approveBefore,
        )
    }

    @Test
    fun `an APPROVED version refuses its own acts, and is superseded by the next approval`() {
        val maker = tenants.createPlatformOperator("maker-approved")
        val checker = tenants.createPlatformOperator("checker-approved")
        val pack = freshPack()
        val first = approved(maker, checker, pack)

        assertRefused(first.id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
            amend(maker, pack, first.id)
        }
        assertRefused(first.id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
            withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, first.id)) }
        }
        assertRefused(first.id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
            withRequestContext { proposals.withdraw(withdrawal(maker, first.id)) }
        }
        assertRefused(first.id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
            returnTo(checker, first.id)
        }
        assertRefused(first.id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
            rejectWith(checker, first.id)
        }
        assertRefused(first.id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
            approve(checker, first.id)
        }

        val next = proposal(maker, pack, JUNE)
        assertEquals(2, next.versionNumber)
        assertEdge(next.id, "PROPOSE", DRAFT to DRAFT, PROPOSE_COLUMNS, changesBefore = 0)
        val nextPending =
            withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, next.id)) }
        val supersedeBefore = changeCount(first.id)
        approve(checker, nextPending.id)

        assertEquals(SUPERSEDED, checkNotNull(versions.findById(first.id)).status)
        assertEdge(
            first.id,
            "SUPERSEDE",
            APPROVED to SUPERSEDED,
            setOf("status", "effective_to"),
            supersedeBefore,
        )
        val supersedeAudit =
            PackVersionTestSupport
                .auditRows(dsl, "regulatory_pack_version.supersede", first.id)
                .single()
        assertEquals(
            LIFECYCLE_KEYS + setOf(PACK_ID, SUPERSEDED_BY),
            keysOf(supersedeAudit.get("metadata", String::class.java)),
        )
    }

    @Test
    fun `terminal versions refuse every act but a proposal, which opens the next version`() {
        val maker = tenants.createPlatformOperator("maker-terminal")
        val checker = tenants.createPlatformOperator("checker-terminal")
        for (status in listOf(SUPERSEDED, REJECTED, CANCELLED)) {
            val pack = freshPack()
            val id = plant(pack, maker, status)

            assertRefused(id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
                amend(maker, pack, id)
            }
            assertRefused(id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
                withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, id)) }
            }
            assertRefused(id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
                withRequestContext { proposals.withdraw(withdrawal(maker, id)) }
            }
            assertRefused(id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
                returnTo(checker, id)
            }
            assertRefused(id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
                rejectWith(checker, id)
            }
            assertRefused(id, RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED) {
                approve(checker, id)
            }

            val next = proposal(maker, pack, JUNE)
            assertEquals(2, next.versionNumber, status.name)
            assertEdge(next.id, "PROPOSE", DRAFT to DRAFT, PROPOSE_COLUMNS, changesBefore = 0)
            assertEquals(status, checkNotNull(versions.findById(id)).status)
        }
    }

    /** Asserts [act] refuses with [code], and that the version and its log are unchanged. */
    private fun assertRefused(
        versionId: UUID,
        code: String,
        act: () -> Any,
    ) {
        val before = checkNotNull(versions.findById(versionId))
        val logBefore = transitionLog.listForVersion(versionId).size
        assertEquals(code, refuse(act))
        assertEquals(before, checkNotNull(versions.findById(versionId)))
        assertEquals(logBefore, transitionLog.listForVersion(versionId).size)
    }

    /**
     * Asserts the last transition-log row of [versionId] is [transition] from [from] to [to], that
     * exactly one `SUCCESS` audit row of its action names the version, and that the change rows the
     * act wrote (those after the first [changesBefore], read before it ran) are decision O's: one
     * `regulatory_pack_version` row per column in [columns], each `ADD` for a proposal and `MODIFY`
     * otherwise. A later act's rows are never mistaken for this one's.
     */
    private fun assertEdge(
        versionId: UUID,
        transition: String,
        statuses: Pair<RegulatoryPackVersionStatus, RegulatoryPackVersionStatus>,
        columns: Set<String>,
        changesBefore: Int,
    ) {
        val (from, to) = statuses
        val last = transitionLog.listForVersion(versionId).last()
        assertEquals(transition, last.transitionName)
        assertEquals(from.name, last.statusFrom)
        assertEquals(to.name, last.statusTo)
        val action = "regulatory_pack_version.${transition.lowercase()}"
        val outcomes =
            PackVersionTestSupport.auditRows(dsl, action, versionId).map {
                it.get("outcome", String::class.java)
            }
        assertEquals(listOf("SUCCESS"), outcomes, action)
        val written = PackVersionTestSupport.changeRecords(dsl, versionId).drop(changesBefore)
        val versionRows = written.filter { it.table == TABLE_VERSION }
        assertEquals(columns, versionRows.map { it.column }.toSet(), action)
        assertEquals(columns.size, versionRows.size, "$action writes one row per column")
        val kind = if (transition == "PROPOSE") "ADD" else "MODIFY"
        assertTrue(versionRows.all { it.kind == kind }, "$action writes $kind rows")
    }

    /** The number of change rows [versionId] has now, to be compared after the act it precedes. */
    private fun changeCount(versionId: UUID): Int =
        PackVersionTestSupport.changeRecords(dsl, versionId).size

    /** The top-level keys of an audit row's metadata text. */
    private fun keysOf(metadata: String): Set<String> =
        MAPPER
            .readTree(metadata)
            .fieldNames()
            .asSequence()
            .toSet()

    /** Runs [act], which must refuse, and returns the refusal's code. */
    private fun refuse(act: () -> Any): String =
        assertFailsWith<ApplicationException>(block = { act() }).code

    private fun proposal(
        maker: UUID,
        pack: Pack,
        effectiveFrom: LocalDate = JAN,
    ): RegulatoryPackVersion =
        withRequestContext {
            proposals.propose(
                ProposePackVersionCommand(
                    maker,
                    pack.id,
                    effectiveFrom,
                    SUMMARY,
                    PackVersionTestSupport.everyClassSet(pack.licenceClass),
                ),
            )
        }

    private fun amend(
        maker: UUID,
        pack: Pack,
        versionId: UUID,
    ): RegulatoryPackVersion =
        withRequestContext {
            proposals.amend(AmendPackVersionCommand(maker, versionId, changed(pack)))
        }

    private fun pending(
        maker: UUID,
        pack: Pack,
    ): RegulatoryPackVersion {
        val draft = proposal(maker, pack)
        return withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, draft.id)) }
    }

    private fun approved(
        maker: UUID,
        checker: UUID,
        pack: Pack,
    ): RegulatoryPackVersion {
        val submitted = pending(maker, pack)
        return approve(checker, submitted.id)
    }

    private fun approve(
        checker: UUID,
        versionId: UUID,
    ): RegulatoryPackVersion =
        withRequestContext { decisions.approve(ApprovePackVersionCommand(checker, versionId)) }

    private fun returnTo(
        checker: UUID,
        versionId: UUID,
    ): RegulatoryPackVersion =
        withRequestContext {
            decisions.returnToDraft(ReturnPackVersionCommand(checker, versionId, REASON))
        }

    private fun rejectWith(
        checker: UUID,
        versionId: UUID,
    ): RegulatoryPackVersion =
        withRequestContext {
            decisions.reject(RejectPackVersionCommand(checker, versionId, REASON))
        }

    private fun withdrawal(
        maker: UUID,
        versionId: UUID,
    ): WithdrawPackVersionCommand = WithdrawPackVersionCommand(maker, versionId, REASON)

    /** A planted version of [status] authored by [maker], as the owner writes it. */
    private fun plant(
        pack: Pack,
        maker: UUID,
        status: RegulatoryPackVersionStatus,
    ): UUID =
        schema.insertVersion(
            pack.id,
            VersionRow(effectiveFrom = JAN, proposedBy = maker).asStatus(status),
        )

    /**
     * The parameters of [pack] with the two sample instrument citations swapped, so the amended set
     * differs from the proposed one and every citation keeps an accepted (instrument) form.
     */
    private fun changed(pack: Pack): List<ProposedParameter> =
        PackVersionTestSupport.everyClassSet(pack.licenceClass).map {
            it.copy(sourceCitation = swapInstrument(it.sourceCitation))
        }

    private fun swapInstrument(citation: String): String =
        when (citation) {
            INSTRUMENT_A -> INSTRUMENT_B
            INSTRUMENT_B -> INSTRUMENT_A
            else -> citation
        }

    /**
     * A `TIER3A` pack with its own regulator, so the pack's identity is unique in the shared
     * database and its amended set can carry the full catalogue's instrument citations.
     */
    private fun freshPack(): Pack {
        val id =
            schema.insertPackRow(
                PackDraft(
                    marketCode = MARKET,
                    regulator = "RE" + counter.incrementAndGet(),
                    licenceClass = TIER3A,
                ),
            )
        return Pack(id, TIER3A)
    }

    /** One pack, as the matrix addresses it. */
    private data class Pack(
        val id: UUID,
        val licenceClass: String,
    )

    private companion object {
        const val MARKET = "XE"
        const val TIER3A = "TIER3A"
        const val SUMMARY = "Matrix summary"
        const val REASON = "Needs a citation"
        const val INSTRUMENT_A = "GN 675 of 2019, reg 46(1)"
        const val INSTRUMENT_B = "LN 82 of 2020, reg 14(3)"
        const val TABLE_VERSION = "regulatory_pack_version"
        const val PACK_ID = "packId"
        const val SUPERSEDED_BY = "supersededBy"

        /** The status keys the shared lifecycle audit command adds to each transition's row. */
        val LIFECYCLE_KEYS = setOf("from", "to")
        val MAPPER = ObjectMapper()

        /** The version columns a proposal adds (decision O). */
        val PROPOSE_COLUMNS =
            setOf(
                "pack_id",
                "version_number",
                "effective_from",
                "change_summary",
                "status",
                "parameter_revision",
            )
        val JAN: LocalDate = LocalDate.of(2045, 1, 1)
        val JUNE: LocalDate = LocalDate.of(2045, 6, 1)
        val counter = AtomicInteger()
    }
}

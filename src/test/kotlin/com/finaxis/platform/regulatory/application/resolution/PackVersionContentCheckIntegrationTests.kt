package com.finaxis.platform.regulatory.application.resolution

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.regulatory.application.catalog.CatalogueSamples
import com.finaxis.platform.regulatory.application.catalog.ValidatedParameter
import com.finaxis.platform.regulatory.application.packs.PackVersionDecisionService
import com.finaxis.platform.regulatory.application.packs.PackVersionDigest
import com.finaxis.platform.regulatory.application.packs.PackVersionProposalService
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackStore
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackVersionStore
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionTransition
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.ParameterDraft
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.VersionRow
import org.jooq.DSLContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The content check against PostgreSQL (#510, decision H). Each tampering runs as the application
 * role inside a transaction the check also runs in, then rolls back, so the tampered row is never
 * committed. The one exception is the residual test (decision O3), which commits a consistent
 * planted version on a fresh `XK` pack; it verifies, so no sweep reports it. Market `XK`, year
 * 2049, regulators `R510K` plus a counter (decision P).
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PackVersionContentCheckIntegrationTests(
    private val check: PackVersionContentCheck,
    private val packs: RegulatoryPackStore,
    private val versions: RegulatoryPackVersionStore,
    appDsl: DSLContext,
    private val transactions: TransactionTemplate,
    database: IsolatedPostgresDatabase,
) {
    // Field-injected to keep the constructor within detekt's six parameters (test precedent).
    @Autowired
    private lateinit var proposals: PackVersionProposalService

    @Autowired
    private lateinit var decisions: PackVersionDecisionService

    @Autowired
    private lateinit var organisations: OrganisationProvisioningService

    private val dsl: DSLContext = database.ownerDsl

    private val tamper = PolicyTamper(appDsl, dsl)

    @AfterEach
    fun restoreTampered() = tamper.restore()

    private val schema = RegulatorySchemaFixture(appDsl, dsl)
    private val support by lazy {
        val tenants = TenantAdminOrganisationFixture(organisations, dsl)
        PolicyTestSupport(proposals, decisions, schema, tenants)
    }

    @Test
    fun `an approved version verifies`() {
        val version = support.approve(support.pack(MARKET, PREFIX), JAN)

        assertIs<ContentVerdict.Verified>(verdictAfter(version.id) {})
    }

    @Test
    fun `a superseded version still verifies`() {
        val pack = support.pack(MARKET, PREFIX)
        val first = support.approve(pack, JAN)
        support.approve(pack, JUL)

        assertEquals(RegulatoryPackVersionStatus.SUPERSEDED, versions.findById(first.id)?.status)
        assertIs<ContentVerdict.Verified>(verdictAfter(first.id) {})
    }

    @Test
    fun `a key inserted into the approved revision is a DIGEST mismatch`() {
        val version =
            support.approve(
                support.pack(MARKET, PREFIX),
                JAN,
                parameters = CatalogueSamples.validVersion(LICENCE_CLASS),
            )

        val verdict =
            verdictAfter(version.id) {
                schema.insertParameter(
                    version.id,
                    ParameterDraft(
                        revision = version.parameterRevision,
                        key = "business_day_convention",
                        valueType = "ENUM",
                        valueJson = "\"FOLLOWING\"",
                        citation = "owner decision 17-12-2026",
                    ),
                )
            }

        assertEquals(ContentVerdict.Mismatch(ContentMismatchReason.DIGEST), verdict)
    }

    /**
     * A value over the catalogue's 4,096-code-point cap, planted in the approved revision, cannot
     * be digested. The check answers `DIGEST` rather than throwing (I1), so the sweep evicts it.
     */
    @Test
    fun `an oversize value planted in the approved revision is a DIGEST mismatch`() {
        val version =
            support.approve(
                support.pack(MARKET, PREFIX),
                JAN,
                parameters = CatalogueSamples.validVersion(LICENCE_CLASS),
            )
        val oversize = "\"" + "a".repeat(OVERSIZE_CHARACTERS) + "\""

        val verdict =
            verdictAfter(version.id) {
                schema.insertParameter(
                    version.id,
                    ParameterDraft(
                        revision = version.parameterRevision,
                        key = "business_day_convention",
                        valueType = "ENUM",
                        valueJson = oversize,
                        citation = "owner decision 17-12-2026",
                    ),
                )
            }

        assertEquals(ContentVerdict.Mismatch(ContentMismatchReason.DIGEST), verdict)
    }

    @Test
    fun `re-pointing to a new revision with a matching digest is an APPROVAL_DIGEST mismatch`() {
        val pack = support.pack(MARKET, PREFIX)
        val version = support.approve(pack, JAN)

        val verdict =
            verdictAfter(version.id) {
                tamper.repointWithChangedCitation(
                    version.id,
                    pack.packCode,
                    JAN,
                    LICENCE_CLASS,
                )
            }

        assertEquals(ContentVerdict.Mismatch(ContentMismatchReason.APPROVAL_DIGEST), verdict)
    }

    @Test
    fun `re-pointing to an identical copy is an APPROVAL_REVISION mismatch`() {
        val version = support.approve(support.pack(MARKET, PREFIX), JAN)

        val verdict =
            verdictAfter(version.id) {
                tamper.copyRevisionUnchanged(version.id)
                tamper.repoint(
                    version.id,
                    revision = 2,
                    digest = checkNotNull(version.contentDigest),
                )
            }

        assertEquals(ContentVerdict.Mismatch(ContentMismatchReason.APPROVAL_REVISION), verdict)
    }

    @Test
    fun `a second APPROVE row is APPROVAL_RECORD_AMBIGUOUS`() {
        val version = support.approve(support.pack(MARKET, PREFIX), JAN)

        val verdict =
            verdictAfter(version.id) {
                schema.insertLogRow(version.id, RegulatoryPackVersionTransition.APPROVE.name)
            }

        assertEquals(
            ContentVerdict.Mismatch(ContentMismatchReason.APPROVAL_RECORD_AMBIGUOUS),
            verdict,
        )
    }

    /**
     * The realistic route to `APPROVAL_RECORD_MISSING` (M1): the application role promotes a
     * pending version in place, and no `APPROVE` row was ever written for it.
     */
    @Test
    fun `a pending version promoted in place without an APPROVE row is APPROVAL_RECORD_MISSING`() {
        val pending = support.pending(support.pack(MARKET, PREFIX), JAN)

        val verdict = verdictAfter(pending.id) { schema.promoteInPlace(pending.id) }

        assertEquals(
            ContentVerdict.Mismatch(ContentMismatchReason.APPROVAL_RECORD_MISSING),
            verdict,
        )
    }

    /**
     * The named residual, promoted form (ADR 0060 Q1, decision O3): a pending version promoted in
     * place by the application role verifies once one consistent `APPROVE` row is planted too.
     */
    @Test
    fun `a promoted pending version with one planted consistent APPROVE row verifies`() {
        val pending = support.pending(support.pack(MARKET, PREFIX), JAN)

        val verdict =
            verdictAfter(pending.id) {
                schema.promoteInPlace(pending.id)
                schema.insertApproveRow(
                    pending.id,
                    digest = checkNotNull(pending.contentDigest),
                    revision = pending.parameterRevision,
                )
            }

        assertIs<ContentVerdict.Verified>(verdict)
    }

    /**
     * The named residual, whole form (ADR 0060 Q1, decision O3): a version inserted whole, with
     * its parameters and one consistent `APPROVE` row, is indistinguishable from an approval and
     * verifies. This test commits its planted version on a fresh `XK` pack. Pinned so that a later
     * control is a visible decision, not a silent change.
     */
    @Test
    fun `a version planted whole with a consistent APPROVE row verifies, the named residual`() {
        val pack = support.pack(MARKET, PREFIX)
        val versionId = plantWhole(pack, PolicyParameterSets.validated(LICENCE_CLASS))

        val version = checkNotNull(versions.findById(versionId))
        assertIs<ContentVerdict.Verified>(
            check.check(version, checkNotNull(packs.findById(pack.id))),
        )
    }

    /**
     * Decision I: the check reads the stored content as it is and never re-judges it against the
     * catalogue. A consistent version with a key the catalogue does not define still verifies.
     */
    @Test
    fun `a consistent version with a parameter key the catalogue does not define verifies`() {
        val pack = support.pack(MARKET, PREFIX)
        val unknown =
            ValidatedParameter(
                parameterKey = UNKNOWN_KEY,
                valueType = RegulatoryParameterValueType.ENUM,
                canonicalValueJson = "\"x\"",
                sourceCitation = "owner decision 17-12-2026",
            )
        val parameters = PolicyParameterSets.validated(LICENCE_CLASS) + unknown

        val verdict =
            checkNotNull(
                transactions.execute { status ->
                    val versionId = plantWhole(pack, parameters)
                    val version = checkNotNull(versions.findById(versionId))
                    check.check(version, checkNotNull(packs.findById(pack.id))).also {
                        status.setRollbackOnly()
                    }
                },
            )

        assertIs<ContentVerdict.Verified>(verdict)
    }

    /**
     * Inserts an approved version of [pack] with [parameters] at revision 1, its digest taken over
     * them, and one consistent `APPROVE` row, all as the application role.
     */
    private fun plantWhole(
        pack: PolicyTestSupport.PackRef,
        parameters: List<ValidatedParameter>,
    ): UUID {
        val digest = PackVersionDigest.of(pack.packCode, 1, JAN, parameters)
        val versionId =
            schema.insertVersion(
                pack.id,
                VersionRow(effectiveFrom = JAN, parameterRevision = 1)
                    .asStatus(RegulatoryPackVersionStatus.APPROVED)
                    .copy(contentDigest = digest),
            )
        parameters.forEach {
            schema.insertParameter(
                versionId,
                ParameterDraft(
                    revision = 1,
                    key = it.parameterKey,
                    valueType = it.valueType.name,
                    valueJson = it.canonicalValueJson,
                    citation = it.sourceCitation,
                ),
            )
        }
        schema.insertApproveRow(versionId, digest = digest, revision = 1)
        return versionId
    }

    /**
     * Runs the check of [versionId] inside a transaction after [tamper] has written to it as the
     * application role, then rolls the whole transaction back.
     */
    private fun verdictAfter(
        versionId: UUID,
        tamper: () -> Unit,
    ): ContentVerdict =
        checkNotNull(
            transactions.execute { status ->
                tamper()
                val version = checkNotNull(versions.findById(versionId))
                val pack = checkNotNull(packs.findById(version.packId))
                check.check(version, pack).also { status.setRollbackOnly() }
            },
        )

    private companion object {
        const val MARKET = "XK"
        const val PREFIX = "R510K"
        const val LICENCE_CLASS = "TIER3A"
        const val UNKNOWN_KEY = "zz_unknown_key"

        /** Five thousand characters, past the catalogue's cap once the quotes are added. */
        const val OVERSIZE_CHARACTERS = 5000
        val JAN: LocalDate = LocalDate.of(2049, 1, 1)
        val JUL: LocalDate = LocalDate.of(2049, 7, 1)
    }
}

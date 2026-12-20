package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.APPROVED
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.PENDING_APPROVAL
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus.SUPERSEDED
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.PackDraft
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.VersionRow
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.support.TransactionTemplate
import java.sql.SQLException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The lifecycle guard of a pack version (ADR 0060 Q18, readiness follow-up 11; `V68`), proved
 * against the application role's own grants. The residual the owner accepted is narrower than
 * before: a stolen role can no longer rewrite the past (reopen a superseded predecessor, cancel an
 * approved version, re-point an approved revision or digest, or rewrite `approved_by`,
 * `approved_at` or `effective_to` by a direct statement), and the two `SECURITY DEFINER` functions
 * refuse every transition the lifecycle never makes. Each refusal is SQLSTATE `42501`.
 *
 * Every probe runs as the application role in a transaction rolled back, so a regression that let
 * one through would not leave a rewritten row for the next test. The setup goes through the
 * services, which is the real write path, and the owner only reads the catalogue. Market `XG`,
 * years 2047 (decision P), a fresh pack per test.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PackVersionLifecycleGuardIntegrationTests(
    private val proposals: PackVersionProposalService,
    private val decisions: PackVersionDecisionService,
    private val appDsl: DSLContext,
    private val transactions: TransactionTemplate,
    organisations: OrganisationProvisioningService,
    database: IsolatedPostgresDatabase,
) {
    private val dsl: DSLContext = database.ownerDsl
    private val tenants = TenantAdminOrganisationFixture(organisations, dsl)
    private val schema = RegulatorySchemaFixture(appDsl, dsl)

    @Test
    fun `the application role cannot cancel an approved version`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-cancel")
        val checker = tenants.createPlatformOperator("checker-cancel")
        val first = approve(maker, checker, pack, JAN)

        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(
                "UPDATE public.regulatory_pack_version SET status = 'CANCELLED', " +
                    "status_reason = 'Withdrawn' WHERE id = ?",
                arrayOf<Any?>(first.id),
            ),
        )
        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(PREPARE_SQL, prepareArgs(first, "APPROVED", "CANCELLED", "Withdrawn")),
        )
        assertEquals(APPROVED, stateOf(first.id).status)
    }

    @Test
    fun `the application role cannot reopen a superseded predecessor`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-reopen")
        val checker = tenants.createPlatformOperator("checker-reopen")
        val first = approve(maker, checker, pack, JAN)
        val second = approve(maker, checker, pack, JUNE)
        assertEquals(SUPERSEDED, stateOf(first.id).status)

        // The follow-up 11 attack, end to end: cancel the newest, reopen the predecessor.
        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(
                "UPDATE public.regulatory_pack_version SET status = 'APPROVED', " +
                    "effective_to = NULL WHERE id = ?",
                arrayOf<Any?>(first.id),
            ),
        )
        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(
                "UPDATE public.regulatory_pack_version SET status = 'CANCELLED', " +
                    "status_reason = 'Withdrawn' WHERE id = ?",
                arrayOf<Any?>(second.id),
            ),
        )
        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(PREPARE_SQL, prepareArgs(first, "SUPERSEDED", "APPROVED", null)),
        )
        assertEquals(SUPERSEDED, stateOf(first.id).status)
        assertEquals(APPROVED, stateOf(second.id).status)
    }

    @Test
    fun `the application role cannot re-point an approved version's revision or digest`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-repoint")
        val checker = tenants.createPlatformOperator("checker-repoint")
        val first = approve(maker, checker, pack, JAN)

        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(
                "UPDATE public.regulatory_pack_version SET parameter_revision = 2 WHERE id = ?",
                arrayOf<Any?>(first.id),
            ),
        )
        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(
                "UPDATE public.regulatory_pack_version SET content_digest = ? WHERE id = ?",
                arrayOf<Any?>(OTHER_DIGEST, first.id),
            ),
        )
        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(
                "UPDATE public.regulatory_pack_version SET parameter_revision = 2, " +
                    "content_digest = ? WHERE id = ?",
                arrayOf<Any?>(OTHER_DIGEST, first.id),
            ),
        )
    }

    @Test
    fun `the application role cannot rewrite an approval's approver, time or window`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-approval")
        val checker = tenants.createPlatformOperator("checker-approval")
        val first = approve(maker, checker, pack, JAN)

        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(
                "UPDATE public.regulatory_pack_version SET approved_by = ? WHERE id = ?",
                arrayOf<Any?>(UUID(0, 7), first.id),
            ),
        )
        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(
                "UPDATE public.regulatory_pack_version SET approved_at = now() WHERE id = ?",
                arrayOf<Any?>(first.id),
            ),
        )
        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(
                "UPDATE public.regulatory_pack_version SET effective_to = DATE '2050-01-01' " +
                    "WHERE id = ?",
                arrayOf<Any?>(first.id),
            ),
        )
    }

    @Test
    fun `prepare_pack_version refuses every transition out of a terminal or approved version`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-terminal")
        val checker = tenants.createPlatformOperator("checker-terminal")
        val first = approve(maker, checker, pack, JAN)
        val approved = approve(maker, checker, pack, JUNE)
        assertEquals(SUPERSEDED, stateOf(first.id).status)
        val rejected = proposeAndSubmit(maker, pack, SEPTEMBER)
        withRequestContext {
            decisions.reject(RejectPackVersionCommand(checker, rejected.id, REASON))
        }
        val withdrawn =
            withRequestContext {
                proposals.propose(
                    ProposePackVersionCommand(maker, pack.id, NOVEMBER, SUMMARY, set(pack)),
                )
            }
        withRequestContext {
            proposals.withdraw(WithdrawPackVersionCommand(maker, withdrawn.id, REASON))
        }

        val probes =
            listOf(
                Probe(approved, "APPROVED", "DRAFT", null),
                Probe(approved, "APPROVED", "CANCELLED", "Withdrawn"),
                Probe(approved, "APPROVED", "PENDING_APPROVAL", null),
                Probe(first, "SUPERSEDED", "APPROVED", null),
                Probe(rejected, "REJECTED", "DRAFT", null),
                Probe(withdrawn, "CANCELLED", "DRAFT", null),
            )
        for (probe in probes) {
            assertEquals(
                INSUFFICIENT_PRIVILEGE,
                refusedBy(
                    PREPARE_SQL,
                    prepareArgs(probe.version, probe.from, probe.to, probe.reason),
                ),
                "${probe.from} to ${probe.to}",
            )
        }
        assertEquals(APPROVED, stateOf(approved.id).status)
    }

    /** One preparation act the function must refuse, on [version] as it stands. */
    private data class Probe(
        val version: RegulatoryPackVersion,
        val from: String,
        val to: String,
        val reason: String?,
    )

    @Test
    fun `approve_pack_version refuses a predecessor that is not the open approved version`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-predecessor")
        val checker = tenants.createPlatformOperator("checker-predecessor")
        val first = approve(maker, checker, pack, JAN)
        val pending = proposeAndSubmit(maker, pack, JUNE)

        // A pending version of the pack, named predecessor absent: the open approved one is the
        // predecessor the function must be given.
        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(APPROVE_SQL, approveArgs(pending, null, null, checker)),
        )
        // A different id, not the open approved version.
        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(APPROVE_SQL, approveArgs(pending, UUID(0, 99), 1L, checker)),
        )
        assertEquals(APPROVED, stateOf(first.id).status)
        assertEquals(PENDING_APPROVAL, stateOf(pending.id).status)
    }

    @Test
    fun `approve_pack_version refuses a version that starts on or before today`() {
        val pack = freshPack()
        val today = LocalDate.now(ZoneOffset.UTC)
        // A pending row planted by the owner-equivalent insert: the Kotlin service refuses this
        // date first, so the function is the second check a stolen role meets.
        val pending =
            schema.insertVersion(
                pack.id,
                VersionRow(effectiveFrom = today, proposedBy = MAKER)
                    .asStatus(RegulatoryPackVersionStatus.PENDING_APPROVAL),
            )
        val row = stateOf(pending)

        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(
                APPROVE_SQL,
                arrayOf<Any?>(
                    pending,
                    row.rowVersion,
                    null,
                    null,
                    CHECKER,
                    OffsetDateTime.now(),
                    OffsetDateTime.now(),
                    CHECKER,
                ),
            ),
        )
        assertEquals(PENDING_APPROVAL, stateOf(pending).status)
    }

    @Test
    fun `approve_pack_version supersedes and approves in one call, a stale row writes nothing`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-atomic-fn")
        val checker = tenants.createPlatformOperator("checker-atomic-fn")
        val first = approve(maker, checker, pack, JAN)
        val pending = proposeAndSubmit(maker, pack, JUNE)
        val before = stateOf(first.id)

        // A stale row version of the pending version: no row, nothing written.
        val stale =
            transactions.execute {
                appDsl
                    .fetch(
                        APPROVE_SQL,
                        *approveArgs(pending, first.id, stateOf(first.id).rowVersion, checker, 0L),
                    ).size
            }
        assertEquals(0, stale)
        assertEquals(before, stateOf(first.id))
        assertEquals(PENDING_APPROVAL, stateOf(pending.id).status)

        // The current row versions: both rows move in the one call.
        val fresh = stateOf(pending.id)
        val approvedRows =
            transactions.execute {
                appDsl
                    .fetch(
                        APPROVE_SQL,
                        *approveArgs(
                            pending,
                            first.id,
                            stateOf(first.id).rowVersion,
                            checker,
                            fresh.rowVersion,
                        ),
                    ).size
            }
        assertEquals(1, approvedRows)
        assertEquals(SUPERSEDED, stateOf(first.id).status)
        assertEquals(JUNE.minusDays(1), stateOf(first.id).effectiveTo)
        assertEquals(APPROVED, stateOf(pending.id).status)
    }

    @Test
    fun `the lifecycle functions are SECURITY DEFINER, owned by the owner, and pin their path`() {
        val catalogue =
            dsl.fetch(
                """
                SELECT p.proname::text AS name, p.prosecdef AS definer,
                       pg_catalog.pg_get_userbyid(p.proowner) = pg_catalog.pg_get_userbyid(
                           (SELECT c.relowner FROM pg_catalog.pg_class c
                            WHERE c.oid = 'public.regulatory_pack_version'::regclass)) AS owned,
                       EXISTS (SELECT 1 FROM unnest(p.proconfig) AS c(setting)
                               WHERE c.setting = 'search_path=pg_catalog, public, pg_temp')
                           AS pinned
                FROM pg_catalog.pg_proc p
                JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                WHERE n.nspname = 'regulatory_lifecycle'
                ORDER BY p.proname
                """.trimIndent(),
            )
        assertEquals(
            listOf("approve_pack_version", "prepare_pack_version"),
            catalogue.map { it.get("name", String::class.java) },
        )
        for (row in catalogue) {
            assertTrue(row.get("definer", Boolean::class.java) == true, "definer")
            assertTrue(row.get("owned", Boolean::class.java) == true, "owned by the table owner")
            assertTrue(row.get("pinned", Boolean::class.java) == true, "search_path pinned")
        }
        val executable =
            appDsl
                .fetchSingle(
                    "SELECT has_function_privilege(current_user, " +
                        "'regulatory_lifecycle.approve_pack_version(uuid,bigint,uuid,bigint,uuid," +
                        "timestamptz,timestamptz,uuid)'::regprocedure, 'EXECUTE') AS ok",
                ).get("ok", Boolean::class.java)
        assertTrue(executable, "the application role executes approve_pack_version")
    }

    @Test
    fun `the application role can lock a version FOR UPDATE and FOR SHARE`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-locks")
        val checker = tenants.createPlatformOperator("checker-locks")
        val first = approve(maker, checker, pack, JAN)

        transactions.execute {
            val select = "SELECT id FROM public.regulatory_pack_version WHERE id = ? "
            assertEquals(1, appDsl.fetch(select + "FOR UPDATE", first.id).size)
            assertEquals(1, appDsl.fetch(select + "FOR SHARE", first.id).size)
        }
    }

    @Test
    fun `approve_pack_version refuses a predecessor closed with a gap before the version`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-gap")
        val checker = tenants.createPlatformOperator("checker-gap")
        val first = approve(maker, checker, pack, JAN)
        val pending = proposeAndSubmit(maker, pack, JUNE)
        // The owner closes the predecessor a month after it opened: a gap of four months before
        // the version. The Kotlin service refuses it as not_contiguous; the function must too.
        dsl.execute(
            "UPDATE public.regulatory_pack_version SET effective_to = ? WHERE id = ?",
            LocalDate.of(2047, 2, 1),
            first.id,
        )
        try {
            assertEquals(
                INSUFFICIENT_PRIVILEGE,
                refusedBy(
                    APPROVE_SQL,
                    approveArgs(pending, first.id, stateOf(first.id).rowVersion, checker),
                ),
            )
            assertEquals(PENDING_APPROVAL, stateOf(pending.id).status)
        } finally {
            dsl.execute(
                "UPDATE public.regulatory_pack_version SET effective_to = NULL WHERE id = ?",
                first.id,
            )
        }
    }

    @Test
    fun `approve_pack_version refuses an approval of a pack that is not ACTIVE`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-retired")
        val checker = tenants.createPlatformOperator("checker-retired")
        val pending = proposeAndSubmit(maker, pack, JAN)
        dsl.execute(
            "UPDATE public.regulatory_pack SET status = 'RETIRED' WHERE id = ?",
            pack.id,
        )
        try {
            assertEquals(
                INSUFFICIENT_PRIVILEGE,
                refusedBy(APPROVE_SQL, approveArgs(pending, null, null, checker)),
            )
            assertEquals(PENDING_APPROVAL, stateOf(pending.id).status)
        } finally {
            dsl.execute("UPDATE public.regulatory_pack SET status = 'ACTIVE' WHERE id = ?", pack.id)
        }
    }

    @Test
    fun `approve_pack_version refuses a named predecessor when the pack has none open`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-none-open")
        val checker = tenants.createPlatformOperator("checker-none-open")
        val pending = proposeAndSubmit(maker, pack, JAN)

        // No approved version exists, so a predecessor named by id has nothing to supersede.
        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(APPROVE_SQL, approveArgs(pending, UUID(0, 99), 1L, checker)),
        )
        assertEquals(PENDING_APPROVAL, stateOf(pending.id).status)
    }

    @Test
    fun `approve_pack_version refuses a predecessor that does not start before the version`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-same-start")
        val checker = tenants.createPlatformOperator("checker-same-start")
        val first = approve(maker, checker, pack, JAN)
        // A planted pending version starting the same day as the approved predecessor.
        val pending =
            schema.insertVersion(
                pack.id,
                VersionRow(versionNumber = 2, effectiveFrom = JAN, proposedBy = MAKER)
                    .asStatus(PENDING_APPROVAL),
            )

        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(
                APPROVE_SQL,
                arrayOf<Any?>(
                    pending,
                    stateOf(pending).rowVersion,
                    first.id,
                    stateOf(first.id).rowVersion,
                    CHECKER,
                    OffsetDateTime.now(),
                    OffsetDateTime.now(),
                    CHECKER,
                ),
            ),
        )
        assertEquals(APPROVED, stateOf(first.id).status)
        assertEquals(PENDING_APPROVAL, stateOf(pending).status)
    }

    @Test
    fun `approve_pack_version reads a bound tenant's business date when it is later than today`() {
        // A tenant bound to the pack whose business date is 01-03-2047: a version starting on or
        // before that date is refused, one starting after it is accepted (ADR 0060 Q2, the
        // greatest business date branch of the function, not only the UTC date).
        val refusedPack = freshPack()
        bindTenantWithBusinessDate(refusedPack, BUSINESS_DATE)
        val early =
            schema.insertVersion(
                refusedPack.id,
                VersionRow(versionNumber = 1, effectiveFrom = FEB_2047, proposedBy = MAKER)
                    .asStatus(PENDING_APPROVAL),
            )
        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(APPROVE_SQL, approveArgsById(early, CHECKER)),
        )
        assertEquals(PENDING_APPROVAL, stateOf(early).status)

        val acceptedPack = freshPack()
        bindTenantWithBusinessDate(acceptedPack, BUSINESS_DATE)
        val later =
            schema.insertVersion(
                acceptedPack.id,
                VersionRow(versionNumber = 1, effectiveFrom = APR_2047, proposedBy = MAKER)
                    .asStatus(PENDING_APPROVAL),
            )
        // Accepted in a rolled-back transaction, so the pack is left as it was.
        val approvedRows =
            transactions.execute { status ->
                val rows = appDsl.fetch(APPROVE_SQL, *approveArgsById(later, CHECKER)).size
                status.setRollbackOnly()
                rows
            }
        assertEquals(1, approvedRows)
        assertEquals(PENDING_APPROVAL, stateOf(later).status)
    }

    @Test
    fun `prepare_pack_version changes nothing when the status it was given is not the row's`() {
        val pack = freshPack()
        val maker = tenants.createPlatformOperator("maker-status-mismatch")
        val draft =
            withRequestContext {
                proposals.propose(
                    ProposePackVersionCommand(maker, pack.id, JAN, SUMMARY, set(pack)),
                )
            }
        val before = stateOf(draft.id)

        // The row is a DRAFT; the caller claims it is PENDING_APPROVAL. The transition is one the
        // function names, so only the row's own status refuses it: zero rows, nothing written.
        val returned =
            transactions.execute {
                appDsl
                    .fetch(
                        PREPARE_SQL,
                        *prepareArgs(draft, "PENDING_APPROVAL", "DRAFT", REASON),
                    ).size
            }

        assertEquals(0, returned)
        assertEquals(before, stateOf(draft.id))
        assertEquals(RegulatoryPackVersionStatus.DRAFT, stateOf(draft.id).status)
    }

    // ----------------------------------------------------------------- helpers

    /** The approval's arguments for a version by id, approved by [checker], with no predecessor. */
    private fun approveArgsById(
        id: UUID,
        checker: UUID,
    ): Array<Any?> =
        arrayOf(
            id,
            stateOf(id).rowVersion,
            null,
            null,
            checker,
            OffsetDateTime.now(),
            OffsetDateTime.now(),
            checker,
        )

    /**
     * Binds a new tenant of market `XG` to [pack] from 2047-01-01 with business date
     * [businessDate], as the owner. The tenant is fresh, so no other pack's answer changes.
     */
    private fun bindTenantWithBusinessDate(
        pack: Pack,
        businessDate: LocalDate,
    ) {
        val organisation = uuidV7()
        dsl.execute(
            "INSERT INTO public.organisation (id, tenant_code, display_name, country_code, " +
                "base_currency_code, timezone, status, created_at, updated_at) " +
                "VALUES (CAST(? AS uuid), ?, 'Guard fixture tenant', 'XG', 'USD', 'UTC', " +
                "'DRAFT', " +
                "now(), now())",
            organisation,
            "guard-$organisation",
        )
        dsl.execute(
            "INSERT INTO public.business_date (organisation_id, current_business_date, status) " +
                "VALUES (CAST(? AS uuid), ?, 'OPEN')",
            organisation,
            businessDate,
        )
        dsl.execute(
            "INSERT INTO public.organisation_regulatory_binding (id, organisation_id, pack_id, " +
                "status, effective_from, requested_by, requested_at, approved_by, decided_at, " +
                "created_at, updated_at) " +
                "SELECT CAST(? AS uuid), CAST(? AS uuid), CAST(? AS uuid), 'ACTIVE', " +
                "DATE '2047-01-01', CAST(? AS uuid), now(), " +
                "CAST(? AS uuid), now(), now(), now()",
            uuidV7(),
            organisation,
            pack.id,
            uuidV7(),
            uuidV7(),
        )
    }

    /** Runs [sql] as the application role in a transaction rolled back; its SQLSTATE. */
    private fun refusedBy(
        sql: String,
        args: Array<Any?>,
    ): String? {
        val failure =
            assertFailsWith<Exception> {
                transactions.execute { status ->
                    appDsl.execute(sql, *args)
                    status.setRollbackOnly()
                }
            }
        return sqlStateOf(failure)
    }

    private fun sqlStateOf(failure: Throwable): String? =
        generateSequence(failure) { it.cause }
            .filterIsInstance<SQLException>()
            .firstNotNullOfOrNull { it.sqlState }

    /** A version's lifecycle columns as the owner reads them. */
    private data class State(
        val status: RegulatoryPackVersionStatus,
        val rowVersion: Long,
        val effectiveTo: LocalDate?,
    )

    private fun stateOf(id: UUID): State =
        dsl
            .fetchSingle(
                "SELECT status, row_version, effective_to FROM public.regulatory_pack_version " +
                    "WHERE id = ?",
                id,
            ).let {
                State(
                    RegulatoryPackVersionStatus.valueOf(it.get("status", String::class.java)),
                    it.get("row_version", Long::class.java),
                    it.get("effective_to", LocalDate::class.java),
                )
            }

    /** The preparation act's arguments: the version as it is, the target and the reason. */
    private fun prepareArgs(
        version: RegulatoryPackVersion,
        from: String,
        to: String,
        reason: String?,
    ): Array<Any?> =
        arrayOf(
            version.id,
            stateOf(version.id).rowVersion,
            from,
            to,
            reason,
            version.parameterRevision,
            version.contentDigest,
            version.submittedBy,
            version.submittedAt,
            OffsetDateTime.now(),
            MAKER,
        )

    /**
     * The approval's arguments: [pending] at its row version, its predecessor by [predecessorId]
     * and [predecessorRowVersion] (both null for a first version), approved by [checker].
     */
    private fun approveArgs(
        pending: RegulatoryPackVersion,
        predecessorId: UUID?,
        predecessorRowVersion: Long?,
        checker: UUID,
        pendingRowVersion: Long = stateOf(pending.id).rowVersion,
    ): Array<Any?> =
        arrayOf(
            pending.id,
            pendingRowVersion,
            predecessorId,
            predecessorRowVersion,
            checker,
            OffsetDateTime.now(),
            OffsetDateTime.now(),
            checker,
        )

    /** Proposes, submits and approves a version of [pack] from [effectiveFrom], as the services. */
    private fun approve(
        maker: UUID,
        checker: UUID,
        pack: Pack,
        effectiveFrom: LocalDate,
    ): RegulatoryPackVersion {
        val submitted = proposeAndSubmit(maker, pack, effectiveFrom)
        return withRequestContext {
            decisions.approve(ApprovePackVersionCommand(checker, submitted.id))
        }
    }

    private fun proposeAndSubmit(
        maker: UUID,
        pack: Pack,
        effectiveFrom: LocalDate,
    ): RegulatoryPackVersion {
        val draft =
            withRequestContext {
                proposals.propose(
                    ProposePackVersionCommand(maker, pack.id, effectiveFrom, SUMMARY, set(pack)),
                )
            }
        return withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, draft.id)) }
    }

    private fun set(pack: Pack): List<ProposedParameter> =
        PackVersionTestSupport.everyClassSet(pack.licenceClass)

    private fun freshPack(): Pack {
        val licenceClass = "P11" + counter.incrementAndGet()
        val id =
            schema.insertPackRow(
                PackDraft(marketCode = MARKET, regulator = REGULATOR, licenceClass = licenceClass),
            )
        return Pack(id, licenceClass)
    }

    /** One pack, as the guard tests address it. */
    private data class Pack(
        val id: UUID,
        val licenceClass: String,
    )

    private companion object {
        const val MARKET = "XG"
        const val REGULATOR = "R511"
        const val SUMMARY = "Lifecycle guard summary"
        const val REASON = "Needs a citation"
        const val INSUFFICIENT_PRIVILEGE = "42501"
        const val OTHER_DIGEST = "2222222222222222222222222222222222222222222222222222222222222222"

        /** `prepare_pack_version`, with each argument typed so a null binds as its type. */
        const val PREPARE_SQL =
            "SELECT * FROM regulatory_lifecycle.prepare_pack_version(" +
                "CAST(? AS uuid), CAST(? AS bigint), CAST(? AS text), CAST(? AS text), " +
                "CAST(? AS text), CAST(? AS integer), CAST(? AS text), CAST(? AS uuid), " +
                "CAST(? AS timestamptz), CAST(? AS timestamptz), CAST(? AS uuid))"

        /** `approve_pack_version`, typed the same way. */
        const val APPROVE_SQL =
            "SELECT * FROM regulatory_lifecycle.approve_pack_version(" +
                "CAST(? AS uuid), CAST(? AS bigint), CAST(? AS uuid), CAST(? AS bigint), " +
                "CAST(? AS uuid), CAST(? AS timestamptz), CAST(? AS timestamptz), CAST(? AS uuid))"

        val MAKER: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
        val CHECKER: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000b2")
        val JAN: LocalDate = LocalDate.of(2047, 1, 1)
        val JUNE: LocalDate = LocalDate.of(2047, 6, 1)
        val FEB_2047: LocalDate = LocalDate.of(2047, 2, 1)
        val APR_2047: LocalDate = LocalDate.of(2047, 4, 1)
        val BUSINESS_DATE: LocalDate = LocalDate.of(2047, 3, 1)
        val SEPTEMBER: LocalDate = LocalDate.of(2047, 9, 1)
        val NOVEMBER: LocalDate = LocalDate.of(2047, 11, 1)
        val counter = AtomicInteger()
    }
}

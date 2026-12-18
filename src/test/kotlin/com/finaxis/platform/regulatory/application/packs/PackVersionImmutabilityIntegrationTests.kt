package com.finaxis.platform.regulatory.application.packs

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.application.ApplicationException
import com.finaxis.platform.lifecycle.TenantAdminOrganisationFixture
import com.finaxis.platform.lifecycle.application.OrganisationProvisioningService
import com.finaxis.platform.lifecycle.withRequestContext
import com.finaxis.platform.regulatory.application.catalog.ProposedParameter
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersion
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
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
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The immutability of an approved pack version (#509, decision L and ADR 0060 Q1), proved two
 * ways: through the services (every act on an approved version is refused, and a new proposal
 * leaves its rows byte-identical), and against the application role's own grants (`V59`), where
 * every change the lifecycle never makes is refused with SQLSTATE `42501`.
 *
 * The residual is pinned, not hidden (ADR 0060 Q1, plan decision O1). `V59`'s grant lets the
 * application role UPDATE an approved version's lifecycle columns (its status, the pointer
 * `parameter_revision`, `content_digest`, the submitted and approved columns, `updated_*` and
 * `row_version`) and INSERT any `regulatory_parameter` row at any revision. Values and citations of
 * a revision cannot change (no UPDATE or DELETE on `regulatory_parameter`); the pointer and the
 * lifecycle are only detected, by #510's digest recomputation. A later grant change is a visible
 * decision. The store guards that refuse the same through the application are in
 * [PackVersionStoreGuardIntegrationTests].
 *
 * Market `XG`, years 2047 (decision P). Every privilege probe runs in a transaction that is rolled
 * back, so a regression that let one through would not leave a rewritten row for the next test.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class PackVersionImmutabilityIntegrationTests(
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
    fun `an approved version refuses every act, and a new proposal leaves its rows identical`() {
        val maker = tenants.createPlatformOperator("maker-immutable")
        val checker = tenants.createPlatformOperator("checker-immutable")
        val pack = freshPack()
        val first = approved(maker, checker, pack, JAN)
        val rowBefore = versionRow(first.id)
        val parametersBefore = parameterRows(first.id)

        for (act in refusedActs(maker, checker, pack, first.id)) {
            assertEquals(RegulatoryPackVersionErrors.TRANSITION_NOT_ALLOWED, refuse(act))
        }

        val next =
            withRequestContext {
                proposals.propose(
                    ProposePackVersionCommand(maker, pack.id, JUNE, SUMMARY, set(pack)),
                )
            }

        assertEquals(2, next.versionNumber)
        assertEquals(rowBefore, versionRow(first.id))
        assertEquals(parametersBefore, parameterRows(first.id))
    }

    @Test
    fun `the application role cannot rewrite an approved version's dates, summary or proposer`() {
        val first = approvedPlanted(freshPack(), JAN)

        val writes =
            listOf(
                "effective_from" to
                    (
                        "UPDATE public.regulatory_pack_version SET effective_from = " +
                            "DATE '2050-01-01' WHERE id = ?" to arrayOf<Any>(first)
                    ),
                "change_summary" to
                    (
                        "UPDATE public.regulatory_pack_version SET change_summary = 'rewritten' " +
                            "WHERE id = ?" to arrayOf<Any>(first)
                    ),
                "proposed_by" to
                    (
                        "UPDATE public.regulatory_pack_version SET proposed_by = ? WHERE id = ?" to
                            arrayOf<Any>(UUID(0, 9), first)
                    ),
                "a parameter's value" to
                    (
                        "UPDATE public.regulatory_parameter SET value = CAST(? AS JSONB) " +
                            "WHERE pack_version_id = ?" to arrayOf<Any>("\"rewritten\"", first)
                    ),
            )
        for ((column, probe) in writes) {
            val (sql, args) = probe
            assertEquals(INSUFFICIENT_PRIVILEGE, refusedBy(sql, args), column)
        }
    }

    @Test
    fun `the application role cannot delete versions, parameters or transition-log rows`() {
        val first = approvedPlanted(freshPack(), JAN)

        val probes =
            listOf(
                "DELETE FROM public.regulatory_pack_version WHERE id = ?",
                "DELETE FROM public.regulatory_parameter WHERE pack_version_id = ?",
                "DELETE FROM public.regulatory_pack_version_transition_log " +
                    "WHERE entity_id = ?",
                "UPDATE public.regulatory_pack_version_transition_log SET reason = 'x' " +
                    "WHERE entity_id = ?",
            )
        for (sql in probes) {
            assertEquals(INSUFFICIENT_PRIVILEGE, refusedBy(sql, arrayOf<Any>(first)), sql)
        }
    }

    /**
     * Detected by `PackVersionContentCheckIntegrationTests` (#510): a re-pointed revision with a
     * rewritten digest is `APPROVAL_DIGEST`. This test pins the grant that allows the write.
     */
    @Test
    fun `an approved revision can still be re-pointed, which #510's digest detection must catch`() {
        val first = approvedPlanted(freshPack(), JAN)

        // The residual, pinned. Rolled back, so the approved content is what it was afterwards.
        transactions.execute { status ->
            val repointed =
                appDsl.execute(
                    "UPDATE public.regulatory_pack_version " +
                        "SET parameter_revision = 2, content_digest = ? WHERE id = ?",
                    OTHER_DIGEST,
                    first,
                )
            assertEquals(
                1,
                repointed,
                "the grant leaves parameter_revision and content_digest open",
            )
            val copied = appDsl.execute(COPY_REVISION_SQL, first)
            assertTrue(copied > 0, "a new revision of an approved version can be inserted")
            status.setRollbackOnly()
        }
        assertEquals(PLANTED_DIGEST, digestOf(first))
    }

    @Test
    fun `the exclusion constraint refuses an overlapping APPROVED row from the application role`() {
        val pack = freshPack()
        approvedPlanted(pack, JAN)

        val failure =
            assertFailsWith<Exception> {
                transactions.execute { status ->
                    schema.insertVersion(
                        pack.id,
                        VersionRow(versionNumber = 2, effectiveFrom = JAN)
                            .asStatus(RegulatoryPackVersionStatus.APPROVED),
                    )
                    status.setRollbackOnly()
                }
            }
        assertEquals(EXCLUSION_VIOLATION, sqlStateOf(failure))
    }

    /** Each act on the approved [id] that the lifecycle must refuse, as one thunk apiece. */
    private fun refusedActs(
        maker: UUID,
        checker: UUID,
        pack: Pack,
        id: UUID,
    ): List<() -> Any> =
        listOf(
            {
                withRequestContext {
                    proposals.amend(
                        AmendPackVersionCommand(maker, id, set(pack)),
                    )
                }
            },
            { withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, id)) } },
            {
                withRequestContext {
                    proposals.withdraw(WithdrawPackVersionCommand(maker, id, REASON))
                }
            },
            {
                withRequestContext {
                    decisions.returnToDraft(ReturnPackVersionCommand(checker, id, REASON))
                }
            },
            {
                withRequestContext {
                    decisions.reject(RejectPackVersionCommand(checker, id, REASON))
                }
            },
            { withRequestContext { decisions.approve(ApprovePackVersionCommand(checker, id)) } },
        )

    /** Runs [act], which must refuse, and returns the refusal's named code. */
    private fun refuse(act: () -> Any): String =
        assertFailsWith<ApplicationException>(block = { act() }).code

    /** Runs [sql] as the application role in a transaction rolled back; its SQLSTATE. */
    private fun refusedBy(
        sql: String,
        args: Array<Any>,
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

    /** The whole version row as JSON text, read as the owner: byte-identical when unchanged. */
    private fun versionRow(id: UUID): String =
        dsl
            .fetchSingle(
                "SELECT row_to_json(v)::text AS row FROM public.regulatory_pack_version v " +
                    "WHERE v.id = ?",
                id,
            ).get("row", String::class.java)

    private fun parameterRows(versionId: UUID): List<String> =
        dsl
            .fetch(
                "SELECT row_to_json(p)::text AS row FROM public.regulatory_parameter p " +
                    "WHERE p.pack_version_id = ? ORDER BY p.parameter_key, p.parameter_revision",
                versionId,
            ).map { it.get("row", String::class.java) }

    private fun digestOf(id: UUID): String? =
        dsl
            .fetchSingle(
                "SELECT content_digest FROM public.regulatory_pack_version WHERE id = ?",
                id,
            ).get("content_digest", String::class.java)

    /** Proposes, submits and approves a version of [pack] from [effectiveFrom], as a service. */
    private fun approved(
        maker: UUID,
        checker: UUID,
        pack: Pack,
        effectiveFrom: LocalDate,
    ): RegulatoryPackVersion {
        val draft =
            withRequestContext {
                proposals.propose(
                    ProposePackVersionCommand(maker, pack.id, effectiveFrom, SUMMARY, set(pack)),
                )
            }
        val submitted =
            withRequestContext { proposals.submit(SubmitPackVersionCommand(maker, draft.id)) }
        return withRequestContext {
            decisions.approve(ApprovePackVersionCommand(checker, submitted.id))
        }
    }

    /**
     * Plants an approved version of [pack] as the application role writes one, with a known digest
     * and one parameter, so the probes have a row to act on.
     */
    private fun approvedPlanted(
        pack: Pack,
        effectiveFrom: LocalDate,
    ): UUID {
        val maker = tenants.createPlatformOperator("maker-planted")
        val id =
            schema.insertVersion(
                pack.id,
                VersionRow(effectiveFrom = effectiveFrom, proposedBy = maker)
                    .asStatus(RegulatoryPackVersionStatus.APPROVED)
                    .copy(contentDigest = PLANTED_DIGEST),
            )
        schema.insertParameter(id)
        return id
    }

    private fun set(pack: Pack): List<ProposedParameter> =
        PackVersionTestSupport.everyClassSet(pack.licenceClass)

    private fun freshPack(): Pack {
        val licenceClass = "P5G" + counter.incrementAndGet()
        val id =
            schema.insertPackRow(
                PackDraft(marketCode = MARKET, regulator = REGULATOR, licenceClass = licenceClass),
            )
        return Pack(id, licenceClass)
    }

    /** One pack, as the immutability tests address it. */
    private data class Pack(
        val id: UUID,
        val licenceClass: String,
    )

    private companion object {
        const val MARKET = "XG"
        const val REGULATOR = "R509"
        const val SUMMARY = "Immutability summary"
        const val REASON = "Needs a citation"
        const val INSUFFICIENT_PRIVILEGE = "42501"
        const val EXCLUSION_VIOLATION = "23P01"
        const val PLANTED_DIGEST =
            "1111111111111111111111111111111111111111111111111111111111111111"
        const val OTHER_DIGEST = "2222222222222222222222222222222222222222222222222222222222222222"
        const val COPY_REVISION_SQL =
            "INSERT INTO public.regulatory_parameter (pack_version_id, parameter_revision, " +
                "parameter_key, value_type, value, source_citation, created_at, created_by) " +
                "SELECT pack_version_id, 2, parameter_key, value_type, value, source_citation, " +
                "now(), created_by FROM public.regulatory_parameter " +
                "WHERE pack_version_id = ? AND parameter_revision = 1"
        val JAN: LocalDate = LocalDate.of(2047, 1, 1)
        val JUNE: LocalDate = LocalDate.of(2047, 6, 1)
        val counter = AtomicInteger()
    }
}

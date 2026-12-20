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
     * V68 (ADR 0060 Q18, readiness follow-up 11): the application role may no longer re-point an
     * approved version. Its grant on `parameter_revision` and `content_digest` is revoked, so both
     * direct writes are refused with SQLSTATE `42501`, and a re-point through the functions is
     * refused too (`prepare_pack_version` never reaches `APPROVED`).
     */
    @Test
    fun `the application role cannot re-point an approved version's revision or digest`() {
        val first = approvedPlanted(freshPack(), JAN)

        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(
                "UPDATE public.regulatory_pack_version SET parameter_revision = 2 WHERE id = ?",
                arrayOf<Any>(first),
            ),
        )
        assertEquals(
            INSUFFICIENT_PRIVILEGE,
            refusedBy(
                "UPDATE public.regulatory_pack_version SET content_digest = ? WHERE id = ?",
                arrayOf<Any>(OTHER_DIGEST, first),
            ),
        )
        assertEquals(PLANTED_DIGEST, digestOf(first))
    }

    /**
     * Detected by `PackVersionContentCheckIntegrationTests` (#510): a re-pointed revision with a
     * rewritten digest is `APPROVAL_DIGEST`. The owner is not bound by the application's grants
     * (V68), so it can still re-point; this plants that on a fresh pack, committed through the
     * owner connection as a plant is (the owner's writes are outside the test's transaction), and
     * asserts only what the owner wrote. The detection itself is in the content-check tests.
     */
    @Test
    fun `the owner can still re-point an approved revision, which #510 detects`() {
        val first = approvedPlanted(freshPack(), JAN)

        val repointed =
            dsl.execute(
                "UPDATE public.regulatory_pack_version " +
                    "SET parameter_revision = 2, content_digest = ? WHERE id = ?",
                OTHER_DIGEST,
                first,
            )
        assertEquals(1, repointed, "the owner is not bound by the application grants")
        assertEquals(OTHER_DIGEST, digestOf(first))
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
        val JAN: LocalDate = LocalDate.of(2047, 1, 1)
        val JUNE: LocalDate = LocalDate.of(2047, 6, 1)
        val counter = AtomicInteger()
    }
}

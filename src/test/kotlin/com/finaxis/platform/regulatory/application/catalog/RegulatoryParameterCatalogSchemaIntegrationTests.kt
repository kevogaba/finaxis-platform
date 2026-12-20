package com.finaxis.platform.regulatory.application.catalog

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.regulatory.application.packs.NewRegulatoryParameter
import com.finaxis.platform.regulatory.application.packs.RegulatoryParameterStore
import com.finaxis.platform.regulatory.domain.RegulatoryLicenceClasses
import com.finaxis.platform.regulatory.domain.RegulatoryParameter
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.Companion.MAKER
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The parameter catalogue against `regulatory_parameter` (`V59`, #506). What the catalogue
 * accepts is stored and read back to the same canonical value, through the real store as the
 * application role. `V59` checks the key, the value type and the citation, not a value's rules, so
 * a value the catalogue refuses is stored too: the catalogue is the only gate on a value, and
 * #509 must call it before it writes. Test packs are created per test with unique licence classes.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class RegulatoryParameterCatalogSchemaIntegrationTests(
    private val store: RegulatoryParameterStore,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) {
    private val fixture = RegulatorySchemaFixture(dsl, database.ownerDsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `every catalogue key's accepted value is stored and read back unchanged`() {
        val versionId = fixture.insertVersion(fixture.insertPack().id)
        val revisions =
            acceptedRevisions().map { set ->
                set.map(::checked).sortedBy { it.parameterKey }
            }
        assertEquals(
            RegulatoryParameterCatalog.keys(),
            revisions.first().map { it.parameterKey }.toSet(),
        )

        inTransaction {
            store.insertAll(
                revisions.flatMapIndexed {
                    index,
                    set,
                    ->
                    set.map { it.newRow(versionId, index + 1) }
                },
            )
        }

        revisions.forEachIndexed { index, expected ->
            // The store orders by parameter_key in the database's collation (#503 owns that
            // ordering), so the test sorts what it reads and does not depend on the collation.
            val stored =
                store.findByRevision(versionId, index + 1).sortedBy { it.parameterKey }
            assertEquals(expected.map { it.parameterKey }, stored.map { it.parameterKey })
            expected.zip(stored).forEach { (want, row) -> assertStored(want, row) }
            assertEquals(emptyList(), RegulatoryParameterDiff.ofStored(stored, stored))
            assertEquals(
                emptyList(),
                RegulatoryParameterDiff.between(expected, stored.map(::recheck)),
            )
        }
    }

    @Test
    fun `a whole licence class's version is stored and diffs to nothing against itself`() {
        val validated =
            RegulatoryParameterCatalog
                .checkVersion(
                    RegulatoryLicenceClasses.TIER3A,
                    CatalogueSamples.validVersion(RegulatoryLicenceClasses.TIER3A),
                ).requireValid()
        val versionId = fixture.insertVersion(fixture.insertPack().id)
        inTransaction { store.insertAll(validated.map { it.newRow(versionId, 1) }) }

        val stored = store.findByRevision(versionId, 1)
        val reread =
            RegulatoryParameterCatalog
                .checkVersion(RegulatoryLicenceClasses.TIER3A, stored.map(::proposal))
                .requireValid()
        assertEquals(validated, reread)
        assertEquals(emptyList(), RegulatoryParameterDiff.ofStored(stored, stored))
        assertEquals(emptyList(), RegulatoryParameterDiff.between(validated, reread))
    }

    @Test
    fun `the database re-spaces a stored value, so a read-back is canonicalised first`() {
        val versionId = fixture.insertVersion(fixture.insertPack().id)
        val canonical = """{"amount":"10000000","currency":"TZS"}"""
        val validated =
            checked(
                proposal(
                    RegulatoryParameterCatalog.MIN_CORE_CAPITAL_AMOUNT,
                    """{"currency":"TZS","amount":"10000000"}""",
                ),
            )
        assertEquals(canonical, validated.canonicalValueJson)
        inTransaction { store.insertAll(listOf(validated.newRow(versionId, 1))) }

        val row = store.findByRevision(versionId, 1).single()
        assertEquals("""{"amount": "10000000", "currency": "TZS"}""", row.valueJson)
        assertEquals(canonical, CanonicalJson.canonicalizeStored(row.valueJson))
        assertStored(validated, row)
    }

    @Test
    fun `the schema stores values the catalogue refuses, so the catalogue is the only gate`() {
        val versionId = fixture.insertVersion(fixture.insertPack().id)
        val rows =
            CatalogueSamples.samples
                .flatMap { sample ->
                    val definition = checkNotNull(RegulatoryParameterCatalog.definition(sample.key))
                    sample.refused
                        .filter { CanonicalJson.parseOrNull(it) != null }
                        .map { json ->
                            // A sample moved to accepted would otherwise silently weaken this test.
                            val proposal =
                                ProposedParameter(sample.key, null, json, sample.citation)
                            assertTrue(
                                RegulatoryParameterCatalog.check(proposal).violations.isNotEmpty(),
                            )
                            NewRegulatoryParameter(
                                packVersionId = versionId,
                                parameterRevision = 0,
                                parameterKey = sample.key,
                                valueType = definition.valueType,
                                valueJson = json,
                                sourceCitation = sample.citation,
                                createdBy = MAKER,
                            )
                        }
                }.mapIndexed { index, row -> row.copy(parameterRevision = index + 1) }
        assertTrue(rows.isNotEmpty())

        inTransaction { store.insertAll(rows) }

        assertTrue(rows.indices.all { store.findByRevision(versionId, it + 1).size == 1 })
    }

    /**
     * The proposals of each revision: revision `n` holds the `n`-th accepted value of every key
     * that has one, so no revision holds a key twice.
     */
    private fun acceptedRevisions(): List<List<ProposedParameter>> {
        val perKey =
            CatalogueSamples.samples.map { sample ->
                (sample.accepted + extraAccepted[sample.key].orEmpty()).map { json ->
                    ProposedParameter(sample.key, null, json, sample.citation)
                }
            }
        return (0 until perKey.maxOf { it.size }).map { index ->
            perKey.mapNotNull { it.getOrNull(index) }
        }
    }

    /**
     * Accepted values beyond the shared samples: a percentage with a trailing zero, a scale-4
     * decimal, the value just below the top (the shared sample "100" is the top), money in a
     * different field order with whitespace and a long integer amount, and a language list kept
     * in the order it was given.
     */
    private val extraAccepted: Map<String, List<String>> =
        mapOf(
            RegulatoryParameterCatalog.MIN_LIQUIDITY_RATIO_PCT to
                listOf("\"1.50\"", "\"0.0001\"", "\"99.9999\""),
            RegulatoryParameterCatalog.MIN_CORE_CAPITAL_AMOUNT to
                listOf(
                    """{"currency":"TZS","amount":"10000000"}""",
                    """{ "amount" : "10000000.10" , "currency" : "TZS" }""",
                    """{"amount":"999999999999999999","currency":"TZS"}""",
                ),
            RegulatoryParameterCatalog.SUPPORTED_LANGUAGES to listOf("""[ "sw" , "en" ]"""),
        )

    private fun checked(proposed: ProposedParameter): ValidatedParameter {
        val check = RegulatoryParameterCatalog.check(proposed)
        assertEquals(emptyList(), check.violations, proposed.parameterKey)
        return checkNotNull(check.parameter)
    }

    private fun proposal(
        key: String,
        json: String,
    ): ProposedParameter =
        ProposedParameter(
            key,
            null,
            json,
            CatalogueSamples.samples.single { it.key == key }.citation,
        )

    private fun proposal(row: RegulatoryParameter): ProposedParameter =
        ProposedParameter(row.parameterKey, row.valueType, row.valueJson, row.sourceCitation)

    /** The stored row judged again by the catalogue, as `PackVersionStoredParameters` does. */
    private fun recheck(row: RegulatoryParameter): ValidatedParameter = checked(proposal(row))

    private fun assertStored(
        expected: ValidatedParameter,
        row: RegulatoryParameter,
    ) {
        assertEquals(expected.parameterKey, row.parameterKey)
        assertEquals(expected.valueType, row.valueType, row.parameterKey)
        assertEquals(expected.sourceCitation, row.sourceCitation, row.parameterKey)
        assertEquals(
            expected.canonicalValueJson,
            CanonicalJson.canonicalizeStored(row.valueJson),
            row.parameterKey,
        )
        assertEquals(expected, recheck(row), row.parameterKey)
    }

    private fun ValidatedParameter.newRow(
        versionId: UUID,
        revision: Int,
    ): NewRegulatoryParameter =
        NewRegulatoryParameter(
            packVersionId = versionId,
            parameterRevision = revision,
            parameterKey = parameterKey,
            valueType = valueType,
            valueJson = canonicalValueJson,
            sourceCitation = sourceCitation,
            createdBy = MAKER,
        )

    private fun <T> inTransaction(block: () -> T): T =
        checkNotNull(transactions.execute { block() })
}

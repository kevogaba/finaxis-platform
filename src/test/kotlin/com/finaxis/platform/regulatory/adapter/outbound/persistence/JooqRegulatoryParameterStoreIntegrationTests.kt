package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.application.packs.NewRegulatoryParameter
import com.finaxis.platform.regulatory.application.packs.RegulatoryParameterStore
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import com.finaxis.platform.regulatory.domain.RegulatoryParameterValueType
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.Companion.MAKER
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture.VersionRow
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * [JooqRegulatoryParameterStore] against PostgreSQL as the application role (#503, `V59`): a
 * revision's parameters are inserted in one statement and read back sorted by key, the JSONB value
 * round-trips as text, and inserting needs a transaction. The key and value CHECKs are
 * [com.finaxis.platform.regulatory.schema.RegulatoryPackSchemaIntegrationTests]'.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqRegulatoryParameterStoreIntegrationTests(
    private val store: RegulatoryParameterStore,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) {
    private val fixture = RegulatorySchemaFixture(dsl, database.ownerDsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `a revision's parameters round-trip sorted by key`() {
        val versionId = fixture.insertVersion(fixture.insertPack().id)

        val inserted =
            inTransaction {
                store.insertAll(
                    listOf(
                        NewRegulatoryParameter(
                            packVersionId = versionId,
                            parameterRevision = 1,
                            parameterKey = "supported_languages",
                            valueType = RegulatoryParameterValueType.LANGUAGE_LIST,
                            valueJson = "[\"en\", \"sw\"]",
                            sourceCitation = "ADR 0060 D12",
                            createdBy = MAKER,
                        ),
                        NewRegulatoryParameter(
                            packVersionId = versionId,
                            parameterRevision = 1,
                            parameterKey = "default_language",
                            valueType = RegulatoryParameterValueType.LANGUAGE,
                            valueJson = "\"en\"",
                            sourceCitation = "ADR 0060 D12",
                            createdBy = MAKER,
                        ),
                    ),
                )
            }

        assertEquals(
            listOf("default_language", "supported_languages"),
            inserted.map { it.parameterKey },
        )
        assertEquals("[\"en\", \"sw\"]", inserted.last().valueJson)
        assertEquals(RegulatoryParameterValueType.LANGUAGE_LIST, inserted.last().valueType)
        assertEquals(MAKER, inserted.first().createdBy)
        assertTrue(inserted.all { it.packVersionId == versionId && it.parameterRevision == 1 })
        assertEquals(inserted, store.findByRevision(versionId, 1))
        assertEquals(emptyList(), store.findByRevision(versionId, 2))
        assertEquals(emptyList(), inTransaction { store.insertAll(emptyList()) })
    }

    @Test
    fun `inserting parameters needs a transaction`() {
        val versionId = fixture.insertVersion(fixture.insertPack().id)

        assertFailsWith<IllegalStateException> {
            store.insertAll(
                listOf(
                    NewRegulatoryParameter(
                        packVersionId = versionId,
                        parameterRevision = 1,
                        parameterKey = "default_language",
                        valueType = RegulatoryParameterValueType.LANGUAGE,
                        valueJson = "\"en\"",
                        sourceCitation = "ADR 0060 D12",
                        createdBy = MAKER,
                    ),
                ),
            )
        }
        assertEquals(emptyList(), store.findByRevision(versionId, 1))
        assertEquals(emptyList(), store.findByRevision(uuidV7(), 1))
    }

    @Test
    fun `parameters are recorded only for a version in preparation`() {
        val packId = fixture.insertPack(marketCode = MARKET).id
        val statuses =
            listOf(
                RegulatoryPackVersionStatus.PENDING_APPROVAL,
                RegulatoryPackVersionStatus.APPROVED,
            )
        statuses.forEachIndexed { index, status ->
            val versionId =
                fixture.insertVersion(
                    packId,
                    VersionRow(
                        versionNumber = index + 1,
                        effectiveFrom = LocalDate.of(2041, 1, 1).plusYears(index.toLong()),
                    ).asStatus(status),
                )

            assertFailsWith<IllegalStateException> {
                inTransaction { store.insertAll(listOf(parameter(versionId))) }
            }
            assertEquals(emptyList(), store.findByRevision(versionId, 1))
        }
    }

    @Test
    fun `parameters of a draft version are recorded`() {
        val versionId = fixture.insertVersion(fixture.insertPack(marketCode = MARKET).id)

        val inserted = inTransaction { store.insertAll(listOf(parameter(versionId))) }

        assertEquals(listOf("default_language"), inserted.map { it.parameterKey })
    }

    @Test
    fun `parameters of a version that does not exist are refused`() {
        assertFailsWith<IllegalStateException> {
            inTransaction { store.insertAll(listOf(parameter(uuidV7()))) }
        }
    }

    private fun parameter(versionId: UUID) =
        NewRegulatoryParameter(
            packVersionId = versionId,
            parameterRevision = 1,
            parameterKey = "default_language",
            valueType = RegulatoryParameterValueType.LANGUAGE,
            valueJson = "\"en\"",
            sourceCitation = "ADR 0060 D12",
            createdBy = MAKER,
        )

    private fun <T> inTransaction(block: () -> T): T =
        checkNotNull(transactions.execute { block() })

    private companion object {
        /** The market reserved for this class (plan decision P: `XA` is the version store's). */
        const val MARKET = "XY"
    }
}

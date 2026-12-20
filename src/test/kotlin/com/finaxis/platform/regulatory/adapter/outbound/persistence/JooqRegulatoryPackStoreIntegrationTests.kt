package com.finaxis.platform.regulatory.adapter.outbound.persistence

import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.SharedTestContainers.IsolatedPostgresDatabase
import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.regulatory.application.packs.RegulatoryPackStore
import com.finaxis.platform.regulatory.domain.RegulatoryPackStatus
import com.finaxis.platform.regulatory.schema.RegulatorySchemaFixture
import org.jooq.DSLContext
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.TestConstructor
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * [JooqRegulatoryPackStore] against PostgreSQL as the application role (#503, `V59`): a pack reads
 * back by id and by code with every column, the share lock needs a transaction and is taken inside
 * one. Packs are written as the owner, because the application role holds no `INSERT` on them.
 */
@Import(PostgresTestConfiguration::class)
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class JooqRegulatoryPackStoreIntegrationTests(
    private val store: RegulatoryPackStore,
    dsl: DSLContext,
    database: IsolatedPostgresDatabase,
    transactionManager: PlatformTransactionManager,
) {
    private val fixture = RegulatorySchemaFixture(dsl, database.ownerDsl)
    private val transactions = TransactionTemplate(transactionManager)

    @Test
    fun `a pack is read by id and by code`() {
        val pack = fixture.insertPack()

        val read = assertNotNull(store.findById(pack.id))
        assertEquals(pack.packCode, read.packCode)
        assertEquals("TZ", read.marketCode)
        assertEquals("TST", read.regulator)
        assertEquals(pack.licenceClass, read.licenceClass)
        assertEquals(RegulatoryPackStatus.ACTIVE, read.status)
        assertEquals(0L, read.rowVersion)
        assertEquals(read, store.findByCode(pack.packCode))
        assertNull(store.findById(uuidV7()))
        assertNull(store.findByCode("ZZ-NONE-X1"))
    }

    @Test
    fun `the application role can take the pack's share lock inside a transaction only`() {
        val pack = fixture.insertPack()

        val locked = transactions.execute { store.lockForShare(pack.id) }

        assertEquals(pack.id, locked?.id)
        assertFailsWith<IllegalStateException> { store.lockForShare(pack.id) }
    }
}

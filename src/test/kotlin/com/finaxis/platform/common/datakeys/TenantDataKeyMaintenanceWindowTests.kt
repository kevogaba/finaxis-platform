package com.finaxis.platform.common.datakeys

import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The window each maintenance step reads in a run (#505, ADR 0041 rotation): one window of
 * `limit` tenants per hour, over a store that is faked so only the offsets are under test.
 */
class TenantDataKeyMaintenanceWindowTests {
    private val store: TenantDataKeyStore = mock()
    private val keys: TenantDataKeyService = mock()
    private val rekey: TenantDataRekeyService = mock()

    @Test
    fun `each hour reads the next window of the retired-key tenants and wraps round`() {
        whenever(store.countOrganisationsWithRetiredKeys()).thenReturn(3)
        whenever(store.countOrganisationsAwaitingKey()).thenReturn(0)
        val offsets = mutableListOf<Int>()
        whenever(store.organisationsWithRetiredKeys(any(), any())).thenAnswer { invocation ->
            offsets += invocation.getArgument<Int>(1)
            emptyList<UUID>()
        }

        (0L..3L).forEach { hour -> maintenanceAt(hour, limit = 1).run() }

        assertEquals(listOf(0, 1, 2, 0), offsets)
    }

    @Test
    fun `each hour reads the next window of the awaiting-key tenants and wraps round`() {
        whenever(store.countOrganisationsAwaitingKey()).thenReturn(2)
        whenever(store.countOrganisationsWithRetiredKeys()).thenReturn(0)
        val offsets = mutableListOf<Int>()
        whenever(store.organisationsAwaitingKey(any(), any())).thenAnswer { invocation ->
            offsets += invocation.getArgument<Int>(1)
            emptyList<UUID>()
        }

        (0L..2L).forEach { hour -> maintenanceAt(hour, limit = 1).run() }

        assertEquals(listOf(0, 1, 0), offsets)
    }

    @Test
    fun `a population that fits in one window is read from the start every hour`() {
        whenever(store.countOrganisationsAwaitingKey()).thenReturn(5)
        whenever(store.countOrganisationsWithRetiredKeys()).thenReturn(5)
        val offsets = mutableListOf<Int>()
        whenever(store.organisationsWithRetiredKeys(any(), any())).thenAnswer { invocation ->
            offsets += invocation.getArgument<Int>(1)
            emptyList<UUID>()
        }
        whenever(store.organisationsAwaitingKey(any(), any())).thenReturn(emptyList())

        (0L..4L).forEach { hour -> maintenanceAt(hour, limit = 5).run() }

        assertEquals(List(5) { 0 }, offsets)
    }

    private fun maintenanceAt(
        hour: Long,
        limit: Int,
    ): TenantDataKeyMaintenance =
        TenantDataKeyMaintenance(
            store = store,
            keys = keys,
            rekey = rekey,
            properties = properties(limit),
            clock =
                Clock.fixed(
                    Instant.ofEpochSecond(hour * SECONDS_PER_HOUR + 1_200),
                    ZoneOffset.UTC,
                ),
        )

    private fun properties(limit: Int): DataKeyProperties =
        DataKeyProperties(
            kek =
                DataKeyProperties.Kek(
                    currentId = "local1",
                    currentKey = "bG9jYWwtZGV2ZWxvcG1lbnQta2VrLWNoYW5nZS1tZSE=",
                ),
            maintenance =
                DataKeyProperties.Maintenance(
                    maxOrganisationsPerRun = limit,
                ),
        )

    private companion object {
        const val SECONDS_PER_HOUR = 3_600L
    }
}

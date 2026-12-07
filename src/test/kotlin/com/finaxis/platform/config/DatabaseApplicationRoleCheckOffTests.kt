package com.finaxis.platform.config

import com.finaxis.platform.config.DatabaseApplicationRoleProperties.Mode
import org.junit.jupiter.api.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.springframework.beans.factory.ObjectProvider
import javax.sql.DataSource

/**
 * With `finaxis.database.application-role-check=OFF` the check touches nothing (#405): it decides
 * from the mode before it asks for the [DataSource], so `OFF` neither resolves the pool bean nor
 * opens a connection. The other modes do ask (and, with no pool available, stop there).
 */
class DatabaseApplicationRoleCheckOffTests {
    @Test
    fun `OFF never asks for the data source`() {
        val provider: ObjectProvider<DataSource> = mock()

        DatabaseApplicationRoleCheck(provider, DatabaseApplicationRoleProperties(Mode.OFF))
            .afterSingletonsInstantiated()

        verifyNoInteractions(provider)
    }

    @Test
    fun `the checking modes ask for it`() {
        listOf(Mode.FAIL, Mode.WARN).forEach { mode ->
            val provider: ObjectProvider<DataSource> = mock()

            DatabaseApplicationRoleCheck(provider, DatabaseApplicationRoleProperties(mode))
                .afterSingletonsInstantiated()

            verify(provider).ifAvailable
        }
    }
}

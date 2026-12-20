package com.finaxis.platform.architecture.fixtures.tenantcipher.adapter.outbound

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.encryptText
import java.util.UUID

/**
 * Non-compliant: a store outside the allow-list that seals a value under the tenant's key.
 * `TenantDataCipherCallerRuleTests` must refuse it, both for holding the cipher and for calling
 * its text extension.
 */
class UnlistedCipherCallerFixture(
    private val cipher: TenantDataCipher,
) {
    /** Seals [text] for [organisationId] under a context of its own. */
    fun seal(
        organisationId: UUID,
        text: String,
    ): String = cipher.encryptText(organisationId, "unlisted:context", text)
}

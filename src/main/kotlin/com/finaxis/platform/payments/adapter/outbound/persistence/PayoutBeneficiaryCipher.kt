package com.finaxis.platform.payments.adapter.outbound.persistence

import com.finaxis.platform.common.datakeys.TenantDataCipher
import com.finaxis.platform.common.datakeys.decryptText
import com.finaxis.platform.common.datakeys.encryptText
import com.finaxis.platform.payments.domain.PayoutBeneficiary
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.util.UUID

/**
 * Seals and opens where a member is paid. Each envelope is bound to its own row, so the copy a
 * payout keeps is sealed again and none can be moved to another.
 */
@Component
@RegisterReflectionForBinding(PayoutBeneficiary::class)
class PayoutBeneficiaryCipher(
    private val cipher: TenantDataCipher,
) {
    /** The envelope of [beneficiary] under [context]. */
    fun seal(
        organisationId: UUID,
        context: String,
        beneficiary: PayoutBeneficiary,
    ): String = cipher.encryptText(organisationId, context, mapper.writeValueAsString(beneficiary))

    /** What [envelope] holds. */
    fun open(
        organisationId: UUID,
        context: String,
        envelope: String,
    ): PayoutBeneficiary =
        mapper.readValue(
            cipher.decryptText(organisationId, context, envelope),
            PayoutBeneficiary::class.java,
        )

    /** Its own mapper, so the API's JSON settings cannot change what a stored row means. */
    private companion object {
        private val mapper: JsonMapper = JsonMapper.builder().findAndAddModules().build()
    }
}

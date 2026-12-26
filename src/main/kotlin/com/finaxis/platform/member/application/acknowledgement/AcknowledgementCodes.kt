package com.finaxis.platform.member.application.acknowledgement

import com.finaxis.platform.common.datakeys.TenantBlindIndex
import com.finaxis.platform.common.datakeys.TenantDataScope
import com.finaxis.platform.common.messaging.MemberMessage
import com.finaxis.platform.common.messaging.MemberMessaging
import com.finaxis.platform.common.messaging.OneTimeValues
import com.finaxis.platform.common.messaging.OneTimeValuesQuery
import com.finaxis.platform.common.messaging.RecipientKind
import com.finaxis.platform.common.messaging.SmsAvailability
import com.finaxis.platform.member.AcknowledgementStatus
import com.finaxis.platform.member.domain.MemberEvents
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.util.UUID

private const val CODE_PLACEHOLDER = "code"
private const val CODE_RANGE = 1_000_000
private const val CODE_DIGITS = 6

/**
 * The SMS codes of acknowledgement requests (ADR 0062 D12, P6). A code is six digits, made inside
 * the send job and returned in memory only; the row keeps its MAC under the tenant's blind-index
 * key, bound to the request. A code lasts [CODE_LIFE] and takes [MAX_ATTEMPTS] tries, and a
 * request is sent at most [MAX_CODES].
 *
 * Each send is named by its number on the request. Only the latest send may mint: a job retried
 * after another code was asked for sends nothing and leaves the newer code alone.
 */
@Service
class AcknowledgementCodes(
    private val store: MemberAcknowledgementStore,
    private val blindIndex: TenantBlindIndex,
    private val messaging: MemberMessaging,
    private val sms: SmsAvailability,
    private val clock: Clock,
) : OneTimeValues {
    private val random = SecureRandom()

    override val eventCode = MemberEvents.ACKNOWLEDGEMENT_REQUESTED

    override val placeholders = setOf(CODE_PLACEHOLDER)

    /** Whether a text message can reach the member: a provider and a phone number. */
    fun canReach(
        organisationId: UUID,
        memberId: UUID,
    ): Boolean = sms.isSmsAvailable() && store.hasPhone(organisationId, memberId)

    /** Asks for the next code of a pending request, ending the one before it. */
    @Transactional(propagation = Propagation.MANDATORY)
    fun send(acknowledgement: AcknowledgementRecord) {
        val organisationId = acknowledgement.organisationId
        val number = store.startCode(organisationId, acknowledgement.id)
        messaging.request(
            MemberMessage(
                organisationId,
                eventCode,
                RecipientKind.MEMBER,
                acknowledgement.memberId,
                dedupeKey(acknowledgement.id, number),
                acknowledgement.id,
            ),
        )
    }

    @Transactional
    override fun mint(query: OneTimeValuesQuery): Map<String, String>? {
        val organisationId = query.organisationId
        val id = query.subjectId ?: return null
        val held = store.lock(organisationId, id)?.takeIf { wants(it, query) } ?: return null
        val code = random.nextInt(CODE_RANGE).toString().padStart(CODE_DIGITS, '0')
        val hmac =
            TenantDataScope.within(organisationId) {
                blindIndex.mac(organisationId, context(held.id), code)
            }
        store.holdCode(organisationId, held.id, hmac, clock.instant().plus(CODE_LIFE))
        return mapOf(CODE_PLACEHOLDER to code)
    }

    /** Whether the locked request still waits for this send's code. */
    private fun wants(
        held: AcknowledgementRecord,
        query: OneTimeValuesQuery,
    ): Boolean {
        val sent = store.codeState(held.organisationId, held.id).codesSent
        return held.status == AcknowledgementStatus.PENDING &&
            !held.expiredAt(clock.instant()) &&
            !held.formWaiting &&
            held.memberId == query.recipientId &&
            query.dedupeKey == dedupeKey(held.id, sent)
    }

    /** Whether [code] is the one whose MAC is [hmac], compared in constant time. */
    fun matches(
        organisationId: UUID,
        acknowledgementId: UUID,
        code: String,
        hmac: ByteArray,
    ): Boolean =
        MessageDigest.isEqual(
            blindIndex.macIfKeyed(organisationId, context(acknowledgementId), code),
            hmac,
        )

    private fun context(acknowledgementId: UUID) =
        "member_acknowledgement.code_hmac:$acknowledgementId"

    private fun dedupeKey(
        acknowledgementId: UUID,
        number: Int,
    ) = "acknowledgement-code:$acknowledgementId:$number"

    /** The limits of a code. */
    companion object {
        /** How long a code can be typed in. */
        val CODE_LIFE: Duration = Duration.ofMinutes(15)

        /** Wrong tries a code takes. */
        const val MAX_ATTEMPTS = 5

        /** Codes a request is sent. */
        const val MAX_CODES = 5
    }
}

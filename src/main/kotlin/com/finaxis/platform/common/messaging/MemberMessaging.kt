package com.finaxis.platform.common.messaging

import java.util.UUID

/** Who a message is for. */
enum class RecipientKind {
    /** A member of the society. */
    MEMBER,

    /** A person related to a member. */
    RELATED_PARTY,
}

/**
 * One message to ask for. [dedupeKey] holds codes and ids only, at most 190 characters.
 * [subjectId] names what the message is about, where the event needs it; [RecipientDirectory] is
 * given it at send time.
 */
data class MemberMessage(
    val organisationId: UUID,
    val eventCode: String,
    val recipientKind: RecipientKind,
    val recipientId: UUID,
    val dedupeKey: String,
    val subjectId: UUID? = null,
)

/** Sends a member message, in the recipient's language, after the caller's work commits. */
fun interface MemberMessaging {
    /**
     * Asks for [message] on every channel its event uses. It requires the caller's transaction,
     * so a rolled-back change sends nothing. A repeat with the same dedupe key asks for nothing
     * new; false says this was such a repeat.
     */
    fun request(message: MemberMessage): Boolean
}

/** Whether this deployment sends text messages at all. */
fun interface SmsAvailability {
    /** False when no SMS provider is configured, so no text message is ever sent. */
    fun isSmsAvailable(): Boolean
}

/** The dispatch a secret value is made for; [dedupeKey] is the one its asker gave. */
data class OneTimeValuesQuery(
    val organisationId: UUID,
    val recipientId: UUID,
    val subjectId: UUID?,
    val dedupeKey: String,
)

/**
 * Secret values an event's text carries, such as a confirmation code. They are made inside the
 * once-only send step, handed to the gateway and forgotten: never stored in plain text, logged or
 * put in a job's arguments. A retried send makes new ones, so an implementation keeps only what
 * checks the latest.
 */
interface OneTimeValues {
    /** The one event these values belong to. */
    val eventCode: String

    /** The template placeholders [mint] fills. */
    val placeholders: Set<String>

    /** New values for this dispatch, or null when it must no longer be sent. */
    fun mint(query: OneTimeValuesQuery): Map<String, String>?
}

/**
 * The dispatch that words are asked for: [dedupeKey] is the one its asker gave, and [language] is
 * the one its template is written in.
 */
data class MessageWordsQuery(
    val organisationId: UUID,
    val recipientId: UUID,
    val subjectId: UUID?,
    val dedupeKey: String,
    val language: String,
)

/**
 * What an event's text says of its subject, such as a date or a reason, worked out by the module
 * the subject belongs to when the message is sent. Unlike [OneTimeValues] it is no secret and is
 * the same however often it is asked for.
 */
interface MessageWords {
    /** The one event these words belong to. */
    val eventCode: String

    /** The template placeholders [of] fills. */
    val placeholders: Set<String>

    /** The words of this dispatch, or null when it must no longer be sent. */
    fun of(query: MessageWordsQuery): Map<String, String>?
}

/**
 * Where and how to reach a recipient, read at send time. [values] fill the template's
 * placeholders; [displayName] is who an email is addressed to, when that is not `member_name`.
 * Personal data: never stored or logged.
 */
data class Recipient(
    val language: String?,
    val values: Map<String, String>,
    val phoneNumber: String?,
    val email: String?,
    val displayName: String? = null,
) {
    override fun toString(): String = "Recipient([redacted])"
}

/**
 * Who a message is being sent to, and for what: an event may name, in [subjectId], the record
 * its address comes from.
 */
data class RecipientQuery(
    val organisationId: UUID,
    val recipientKind: RecipientKind,
    val recipientId: UUID,
    val eventCode: String,
    val subjectId: UUID? = null,
)

/** Says who a recipient is. */
fun interface RecipientDirectory {
    /** The recipient, or null when the tenant has none such. */
    fun resolve(query: RecipientQuery): Recipient?
}

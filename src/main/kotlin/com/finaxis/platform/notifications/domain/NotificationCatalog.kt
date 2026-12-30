package com.finaxis.platform.notifications.domain

/** How a message travels. */
enum class NotificationChannel {
    /** A text message. */
    SMS,

    /** An email. */
    EMAIL,
}

/** The permission codes of the message templates (`V80`). */
object NotificationPermissions {
    /** Read the templates. */
    const val TEMPLATE_VIEW = "notification_template.view"

    /** Change the tenant's own templates. */
    const val TEMPLATE_MANAGE = "notification_template.manage"

    /** Change the platform default templates, in the platform organisation (`V91`). */
    const val DEFAULT_TEMPLATE_MANAGE = "notification_default_template.manage"
}

private const val MEMBER_NAME = "member_name"
private const val SOCIETY_NAME = "society_name"
private val APPLICANT = setOf(MEMBER_NAME, SOCIETY_NAME)
private val MEMBER = APPLICANT + "member_number"

/**
 * The closed catalogue of events a message is sent for (ADR 0062, "Notification event"), with the
 * channels each uses and the `{placeholder}` names its templates may hold. [required] names the
 * placeholders a template body cannot leave out.
 */
enum class NotificationEvent(
    val code: String,
    val placeholders: Set<String>,
    val channels: Set<NotificationChannel> = NotificationChannel.entries.toSet(),
    val required: Set<String> = emptySet(),
) {
    /** An application was submitted. */
    APPLICATION_SUBMITTED("member.application.submitted", APPLICANT),

    /** An application was returned for correction. */
    APPLICATION_RETURNED("member.application.returned", APPLICANT),

    /** An application was rejected; the text gives no reason. */
    APPLICATION_REJECTED("member.application.rejected", APPLICANT),

    /** An application was approved. */
    APPLICATION_APPROVED("member.application.approved", APPLICANT),

    /** A member was admitted. */
    MEMBER_ADMITTED("member.admitted", MEMBER),

    /** A KYC review falls due. */
    KYC_DUE("member.kyc.due", MEMBER + "due_date"),

    /** A member's KYC has expired. */
    KYC_EXPIRED("member.kyc.expired", MEMBER),

    /** A member was suspended. */
    MEMBER_SUSPENDED("member.suspended", MEMBER),

    /** A member became dormant. */
    MEMBER_DORMANT("member.dormant", MEMBER),

    /** An exit was requested. */
    EXIT_REQUESTED("member.exit.requested", MEMBER),

    /** A member exited. */
    MEMBER_EXITED("member.exited", MEMBER),

    /**
     * A member has died; told to their nominees by #547c. `member_name` is the member who died,
     * not the recipient.
     */
    DECEASED_NOMINEE("member.deceased.nominee", APPLICANT),

    /** An admitted member's contact details changed, told to the old number by SMS only. */
    MEMBER_CONTACT_CHANGED(
        "member.contact.changed",
        MEMBER,
        channels = setOf(NotificationChannel.SMS),
    ),

    /** A member has paid less for their shares than is due by now. */
    SHARES_OVERDUE("member.shares.overdue", MEMBER),

    /** A fixed or called deposit reached its end. */
    DEPOSIT_MATURED("member.deposit.matured", MEMBER),

    /** A standing order on savings could not be carried out, and is not tried again. */
    STANDING_INSTRUCTION_FAILED("member.standing_instruction.failed", MEMBER),

    /** A member has paid less into their monthly deposits than was agreed. */
    DEPOSITS_BEHIND("member.deposits.behind", MEMBER),

    /** A savings account turned dormant, because its member no longer uses it. */
    SAVINGS_DORMANT("member.savings.dormant", MEMBER),

    /** Savings are unclaimed, and leave the account unless the member comes for them. */
    SAVINGS_UNCLAIMED("member.savings.unclaimed", MEMBER),

    /** A loan application was handed in. */
    LOAN_RECEIVED("member.loan.received", MEMBER),

    /** A loan application was refused; the text says why in the words of a closed list. */
    LOAN_REFUSED("member.loan.refused", MEMBER + "reason", required = setOf("reason")),

    /** A loan application was agreed to, and its offer waits for the member. */
    LOAN_OFFERED("member.loan.offered", MEMBER),

    /** A loan runs from now on. */
    LOAN_PAID_OUT("member.loan.paid_out", MEMBER),

    /** An instalment of a loan falls due soon. */
    LOAN_DUE_SOON("member.loan.due_soon", MEMBER + "due_date"),

    /** A member is late with a loan. */
    LOAN_IN_ARREARS("member.loan.in_arrears", MEMBER),

    /** A confirmation code is sent, by SMS only. */
    ACKNOWLEDGEMENT_REQUESTED(
        "member.acknowledgement.requested",
        APPLICANT + "code",
        channels = setOf(NotificationChannel.SMS),
        required = setOf("code"),
    ),
    ;

    /** Lookups over the catalogue. */
    companion object {
        /** The event of [code], or null. */
        fun of(code: String): NotificationEvent? = entries.firstOrNull { it.code == code }
    }
}

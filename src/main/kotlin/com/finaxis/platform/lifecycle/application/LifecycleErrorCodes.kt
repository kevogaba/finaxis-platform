package com.finaxis.platform.lifecycle.application

import com.finaxis.platform.lifecycle.domain.FoundationLifecycleDefinitions

/**
 * Stable public error codes the lifecycle module supplies to the shared
 * [com.finaxis.platform.common.application.ApplicationException] family, so lifecycle failures
 * surface through the existing RFC 9457 problem contract without a parallel exception hierarchy.
 *
 * Deliberately sparse. Most lifecycle conflicts are raised with the family's default `conflict`
 * code, which is adequate while the only thing a caller can do about them is read the message. A
 * code is added here when a caller has to **tell one failure from another to act on it** - which is
 * what a lock-wait expiry is: retryable, and distinguishable from the optimistic-lock conflict the
 * same method raises when someone else got there first.
 */
object LifecycleErrorCodes {
    /** A maker-checker switch of ADR 0066 was to be turned off without a switch request. */
    const val MAKER_CHECKER_SWITCH_NEEDS_APPROVAL = "lifecycle.maker_checker_switch_needs_approval"

    /** `payments_through_receipts` was to be turned off, which would open a second way in. */
    const val RECEIPTS_ONLY_IS_FINAL = "lifecycle.payments_through_receipts_is_final"

    /** The setting named is not a maker-checker switch a request may turn off. */
    const val MAKER_CHECKER_SWITCH_UNKNOWN = "lifecycle.not_a_maker_checker_switch"

    /** The switch is already off, so there is nothing to request. */
    const val MAKER_CHECKER_SWITCH_ALREADY_OFF = "lifecycle.maker_checker_switch_already_off"

    /** A request to turn this switch off already waits for a decision. */
    const val MAKER_CHECKER_SWITCH_REQUEST_PENDING =
        "lifecycle.maker_checker_switch_request_pending"

    /** The request has been decided or withdrawn. */
    const val MAKER_CHECKER_SWITCH_REQUEST_NOT_PENDING =
        "lifecycle.maker_checker_switch_request_not_pending"

    /** The requester may not approve or reject their own request. */
    const val MAKER_CHECKER_SWITCH_SELF_DECISION = "lifecycle.maker_checker_switch_self_decision"

    /** Only the requester withdraws a request. */
    const val MAKER_CHECKER_SWITCH_NOT_REQUESTER = "lifecycle.maker_checker_switch_not_requester"

    /** The requester no longer holds the permission, so their request cannot be approved. */
    const val MAKER_CHECKER_SWITCH_REQUEST_STALE = "lifecycle.maker_checker_switch_request_stale"

    /**
     * A business-date mutation could not take its lock within the configured bound.
     *
     * Retryable, and deliberately bounded: a queued exclusive request also makes every new posting
     * for the tenant queue behind it, so a mutation that cannot get in must give up rather than
     * stall the ledger. See [BusinessDateProperties].
     */
    const val BUSINESS_DATE_LOCK_TIMEOUT = "lifecycle.business_date_lock_timeout"

    /** The day may not end while a blocking check fails and no override covers it (#582). */
    const val END_OF_DAY_BLOCKED = "lifecycle.end_of_day_blocked"

    /** Whoever authorised the override may not be the one who ends the day under it (#582). */
    const val END_OF_DAY_OPERATOR_AUTHORISED = "lifecycle.end_of_day_operator_authorised"

    /** Every check an override may cover passes, so there is nothing to override (#582). */
    const val END_OF_DAY_NOTHING_TO_OVERRIDE = "lifecycle.end_of_day_nothing_to_override"

    /** An override of this day waits, or already covers what fails (#582). */
    const val END_OF_DAY_OVERRIDE_OPEN = "lifecycle.end_of_day_override_open"

    /** The override has been decided, used or withdrawn (#582). */
    const val END_OF_DAY_OVERRIDE_NOT_PENDING = "lifecycle.end_of_day_override_not_pending"

    /** The business date is no longer the open day the override was asked for (#582). */
    const val END_OF_DAY_OVERRIDE_STALE = "lifecycle.end_of_day_override_stale"

    /** The person who asked may not decide their own override (#582). */
    const val END_OF_DAY_OVERRIDE_SELF_DECISION = "lifecycle.end_of_day_override_self_decision"

    /** Only the person who asked withdraws an override (#582). */
    const val END_OF_DAY_OVERRIDE_NOT_REQUESTER = "lifecycle.end_of_day_override_not_requester"

    /**
     * A platform checker step was refused because the tenant already has its own active members or
     * branches beyond the bootstrap ones, so its own approvers must approve (ADR 0028).
     */
    const val PLATFORM_CHECKER_CLOSED = "lifecycle.platform_checker_closed"

    /** The safe detail that accompanies [PLATFORM_CHECKER_CLOSED]. */
    const val PLATFORM_CHECKER_CLOSED_DETAIL =
        "The tenant already has its own active members or branches, so its own approvers must " +
            "approve this."

    /**
     * A tenant approval was refused because the approving platform user is the account the draft
     * names as the tenant's initial administrator, which the bootstrap would then have to approve.
     */
    const val APPROVER_IS_INITIAL_ADMINISTRATOR = "lifecycle.approver_is_initial_administrator"

    /** The safe detail that accompanies [APPROVER_IS_INITIAL_ADMINISTRATOR]. */
    const val APPROVER_IS_INITIAL_ADMINISTRATOR_DETAIL =
        "The approver cannot be the tenant's initial administrator."

    /**
     * A branch approval was refused because the approver amended the branch (has a successful
     * `branch.update` on it), so one person cannot amend, resubmit and approve another's draft.
     */
    const val APPROVER_IS_BRANCH_MODIFIER = "lifecycle.approver_is_branch_modifier"

    /** The safe detail that accompanies [APPROVER_IS_BRANCH_MODIFIER]. */
    const val APPROVER_IS_BRANCH_MODIFIER_DETAIL =
        "The approver cannot be someone who amended the branch."

    /**
     * A branch approval was refused because the approver made the branch: its creator, or, on the
     * platform route, also the submitter of the current submission. The branch analogue of
     * [APPROVER_IS_TENANT_MAKER].
     */
    const val APPROVER_IS_BRANCH_MAKER = "lifecycle.approver_is_branch_maker"

    /** The safe detail that accompanies [APPROVER_IS_BRANCH_MAKER]. */
    const val APPROVER_IS_BRANCH_MAKER_DETAIL =
        "The approver cannot be the branch's creator or submitter."

    /** A membership approval was refused because the approver is the user who invited it. */
    const val APPROVER_IS_MEMBERSHIP_MAKER = "lifecycle.approver_is_membership_maker"

    /** The safe detail that accompanies [APPROVER_IS_MEMBERSHIP_MAKER]. */
    const val APPROVER_IS_MEMBERSHIP_MAKER_DETAIL = "The approver cannot be the member's inviter."

    /** A membership approval was refused because the approver is the invited user themself. */
    const val APPROVER_IS_MEMBERSHIP_BENEFICIARY = "lifecycle.approver_is_membership_beneficiary"

    /** The safe detail that accompanies [APPROVER_IS_MEMBERSHIP_BENEFICIARY]. */
    const val APPROVER_IS_MEMBERSHIP_BENEFICIARY_DETAIL =
        "The approver cannot be the invited user."

    /**
     * A checker decision on a pending tenant (approve, reject or return) was refused because the
     * actor is its maker: the requester of the draft or the submitter of the current submission.
     */
    const val APPROVER_IS_TENANT_MAKER = "lifecycle.approver_is_tenant_maker"

    /** The safe detail that accompanies [APPROVER_IS_TENANT_MAKER]. */
    const val APPROVER_IS_TENANT_MAKER_DETAIL =
        "The checker cannot be the tenant's requester or submitter."

    /**
     * A tenant approval or rejection was refused because the actor amended the tenant (has a
     * successful `organisation.amend_draft` on it), so one person cannot amend, resubmit and
     * decide another's draft. The tenant analogue of [APPROVER_IS_BRANCH_MODIFIER].
     */
    const val APPROVER_IS_TENANT_MODIFIER = "lifecycle.approver_is_tenant_modifier"

    /** The safe detail that accompanies [APPROVER_IS_TENANT_MODIFIER]. */
    const val APPROVER_IS_TENANT_MODIFIER_DETAIL =
        "The checker cannot be someone who amended the tenant."

    /**
     * The reserved `PLATFORM` organisation was named as the target of a tenant lifecycle action
     * (amend, submit, approve, reject, return, suspend, reactivate, deprovision, bootstrap retry).
     * It is the identity every platform principal authenticates against, so it is never a tenant
     * to be moved through the tenant lifecycle: a refusal, not a 404, because the organisation
     * does exist and the caller is entitled to know why the action is not available.
     */
    const val PLATFORM_ORGANISATION_PROTECTED = "lifecycle.platform_organisation_protected"

    /** The safe detail that accompanies [PLATFORM_ORGANISATION_PROTECTED]. */
    const val PLATFORM_ORGANISATION_PROTECTED_DETAIL =
        FoundationLifecycleDefinitions.PLATFORM_ORGANISATION_PROTECTED_DETAIL

    /**
     * A discard was asked for the organisation's head office. The bootstrap seeds it as a draft
     * and tenant approval submits and activates it, so abandoning it would leave the tenant
     * unable to be approved (ADR 0036). A refusal, not a 404: the branch exists.
     */
    const val HEAD_OFFICE_BRANCH_PROTECTED = "lifecycle.head_office_branch_protected"

    /** The safe detail that accompanies [HEAD_OFFICE_BRANCH_PROTECTED]. */
    const val HEAD_OFFICE_BRANCH_PROTECTED_DETAIL =
        "The head office branch cannot be discarded; it is activated with the tenant."

    /**
     * An invitation resend was asked for a member whose account is not `INVITED`: it has not been
     * provisioned yet (retry or approve it) or it has already logged in (nothing to resend).
     */
    const val INVITATION_RESEND_NOT_APPLICABLE = "lifecycle.invitation_resend_not_applicable"

    /** The safe detail that accompanies [INVITATION_RESEND_NOT_APPLICABLE]. */
    const val INVITATION_RESEND_NOT_APPLICABLE_DETAIL =
        "An invitation can be resent only to an account that is invited and has not signed in."

    /** An invitation was resent inside the cooldown of the previous send. */
    const val INVITATION_RESEND_TOO_SOON = "lifecycle.invitation_resend_too_soon"

    /** The safe detail that accompanies [INVITATION_RESEND_TOO_SOON]. */
    const val INVITATION_RESEND_TOO_SOON_DETAIL =
        "This invitation was sent a moment ago; wait before sending it again."

    /** A membership suspension or revocation refused because it is the caller's own (ADR 0043). */
    const val SELF_MEMBERSHIP_CHANGE = "lifecycle.self_membership_change"

    /** The safe detail that accompanies [SELF_MEMBERSHIP_CHANGE]. */
    const val SELF_MEMBERSHIP_CHANGE_DETAIL =
        "A member cannot suspend or revoke their own membership."

    /** An account suspension or deactivation refused because it is the caller's own (ADR 0043). */
    const val SELF_ACCOUNT_CHANGE = "lifecycle.self_account_change"

    /** The safe detail that accompanies [SELF_ACCOUNT_CHANGE]. */
    const val SELF_ACCOUNT_CHANGE_DETAIL = "A user cannot suspend or deactivate their own account."
}

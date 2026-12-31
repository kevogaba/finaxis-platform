package com.finaxis.platform.segregation

/**
 * The part of [SegregationRegistry.PATH_VARIABLE_KIND_OVERRIDES] about what is kept of one member:
 * employments, reviews, status changes, exits and acknowledgements. Each route is probed against
 * the member whose state reaches its check.
 */
internal object MemberPathKinds {
    /** Keyed as the registry's own are. */
    val OVERRIDES: Map<String, PathKind> =
        mapOf(
            "PUT /api/{version}/members/{member_id}/employments|{member_id}" to
                resource(ResourceKind.EMPLOYED_MEMBER),
            "GET /api/{version}/members/{member_id}/employments|{member_id}" to
                resource(ResourceKind.EMPLOYED_MEMBER),
            // A review is of an admitted member (#546).
            "GET /api/{version}/members/{member_id}/kyc-reviews|{member_id}" to
                resource(ResourceKind.REVIEWED_MEMBER),
            "GET /api/{version}/members/{member_id}/kyc-reviews/readiness|{member_id}" to
                resource(ResourceKind.REVIEWED_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/kyc-reviews/{review_id}/submit|{member_id}" to
                resource(ResourceKind.REVIEWED_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/kyc-reviews/{review_id}/withdraw|{member_id}" to
                resource(ResourceKind.REVIEWED_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/kyc-reviews/{review_id}/approve|{member_id}" to
                resource(ResourceKind.REVIEWED_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/kyc-reviews/{review_id}/return|{member_id}" to
                resource(ResourceKind.REVIEWED_MEMBER),
            // A status change is of an admitted member (#547).
            "GET /api/{version}/members/{member_id}/status-requests|{member_id}" to
                resource(ResourceKind.SUSPENDING_MEMBER),
            "POST /api/{version}/members/{member_id}/status-requests|{member_id}" to
                resource(ResourceKind.ADMITTED_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/status-requests/{request_id}/approve|{member_id}" to
                resource(ResourceKind.SUSPENDING_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/status-requests/{request_id}/reject|{member_id}" to
                resource(ResourceKind.SUSPENDING_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/status-requests/{request_id}/withdraw|{member_id}" to
                resource(ResourceKind.SUSPENDING_MEMBER),
            // Shares are divided among nominees only once a death is recorded (#561).
            "GET /api/{version}/share-accounts/{share_account_id}" +
                "/nominee-parts|{share_account_id}" to
                resource(ResourceKind.DECEASED_SHARE_ACCOUNT),
            // Only a term that runs can be ended early.
            "GET /api/{version}/deposits/savings-accounts/{savings_account_id}" +
                "/running-term/early-ending|{savings_account_id}" to
                resource(ResourceKind.FIXED_SAVINGS_ACCOUNT),
            // An exit is of an admitted member (#547).
            "GET /api/{version}/members/{member_id}/exits|{member_id}" to
                resource(ResourceKind.EXITING_MEMBER),
            "POST /api/{version}/members/{member_id}/exits|{member_id}" to
                resource(ResourceKind.ADMITTED_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/exits/{exit_id}/resolution|{member_id}" to
                resource(ResourceKind.EXITING_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/exits/{exit_id}/documents/{document_type}|{member_id}" to
                resource(ResourceKind.EXITING_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/exits/{exit_id}/withdraw|{member_id}" to
                resource(ResourceKind.EXITING_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/exits/{exit_id}/withdrawal/approve|{member_id}" to
                resource(ResourceKind.EXITING_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/exits/{exit_id}/withdrawal/reject|{member_id}" to
                resource(ResourceKind.EXITING_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/exits/{exit_id}/withdrawal/cancel|{member_id}" to
                resource(ResourceKind.EXITING_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/exits/{exit_id}/complete|{member_id}" to
                resource(ResourceKind.EXITING_MEMBER),
            // A request is made of an admitted member (#548).
            "GET /api/{version}/members/{member_id}/acknowledgements|{member_id}" to
                resource(ResourceKind.ACKNOWLEDGED_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/acknowledgements/{acknowledgement_id}/signed-form|{member_id}" to
                resource(ResourceKind.ACKNOWLEDGED_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/acknowledgements/{acknowledgement_id}/signed-form/confirm|{member_id}" to
                resource(ResourceKind.ACKNOWLEDGED_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/acknowledgements/{acknowledgement_id}/signed-form/return|{member_id}" to
                resource(ResourceKind.ACKNOWLEDGED_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/acknowledgements/{acknowledgement_id}/resend|{member_id}" to
                resource(ResourceKind.ACKNOWLEDGED_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/acknowledgements/{acknowledgement_id}/confirm|{member_id}" to
                resource(ResourceKind.ACKNOWLEDGED_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/acknowledgements/{acknowledgement_id}/decline|{member_id}" to
                resource(ResourceKind.ACKNOWLEDGED_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/acknowledgements/{acknowledgement_id}/cancel|{member_id}" to
                resource(ResourceKind.ACKNOWLEDGED_MEMBER),
        )

    private fun resource(kind: ResourceKind): PathKind = PathKind.Resource(kind)
}

package com.finaxis.platform.segregation

/**
 * The part of [SegregationRegistry.PATH_VARIABLE_KIND_OVERRIDES] about routes whose answer depends
 * on the state of the row named, but for those [MemberPathKinds] holds.
 */
internal object RoutePathKinds {
    /** Keyed as the registry's own are. */
    val OVERRIDES: Map<String, PathKind> =
        mapOf(
            "POST /api/{version}/checkoff-cycles/{checkoff_cycle_id}/schedule" +
                "|{checkoff_cycle_id}" to resource(ResourceKind.OPEN_CHECKOFF_CYCLE),
            // An admitted member is paid (#572).
            "GET /api/{version}/members/{member_id}/payout-accounts|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            "GET /api/{version}/members/{member_id}/payout-accounts" +
                "/{payout_account_id}/details|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            "POST /api/{version}/members/{member_id}/payout-accounts" +
                "/{payout_account_id}/approve|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            "POST /api/{version}/members/{member_id}/payout-accounts" +
                "/{payout_account_id}/reject|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            "POST /api/{version}/members/{member_id}/payout-accounts" +
                "/{payout_account_id}/withdraw|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            "POST /api/{version}/members/{member_id}/payout-accounts" +
                "/{payout_account_id}/end|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            // Only a member who has an account has a statement (#594).
            "GET /api/{version}/deposits/member-statements/{member_id}|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            // Another member, who has no proposal waiting.
            "POST /api/{version}/members/{member_id}/payout-accounts|{member_id}" to
                resource(ResourceKind.ADMITTED_MEMBER),
            // Money is held for an admitted member (#573).
            "GET /api/{version}/members/{member_id}/held-money|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            "GET /api/{version}/members/{member_id}/obligations|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            "POST /api/{version}/members/{member_id}/held-money/applications|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            "POST /api/{version}/members/{member_id}/held-money/payouts|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            // A loan takes files of its own kinds (#608).
            "POST /api/{version}/loan-applications/{loan_application_id}" +
                "/documents/{document_type}|{document_type}" to
                PathKind.NotAnId(
                    "a document type is a catalogue name, not an id",
                    "loan_document_type",
                ),
            // Only an application that was decided has an offer, and an appraisal on record (#608).
            "GET /api/{version}/loan-applications/{loan_application_id}/offer|" +
                "{loan_application_id}" to resource(ResourceKind.OFFERED_LOAN_APPLICATION),
            "GET /api/{version}/loan-applications/{loan_application_id}/appraisal|" +
                "{loan_application_id}" to resource(ResourceKind.OFFERED_LOAN_APPLICATION),
            // The offer names the security, so an offered application answers for it (#613).
            "GET /api/{version}/loan-applications/{loan_application_id}/security|" +
                "{loan_application_id}" to resource(ResourceKind.OFFERED_LOAN_APPLICATION),
            // Only an accepted application is paid out, and of this one a part is left (#610).
            "GET /api/{version}/loan-applications/{loan_application_id}/payout-outlook|" +
                "{loan_application_id}" to resource(ResourceKind.DISBURSED_LOAN_APPLICATION),
            // A change is made to an admitted member (#545).
            "GET /api/{version}/members/{member_id}/changes|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            "GET /api/{version}/members/{member_id}/changes/{change_id}|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            "POST /api/{version}/members/{member_id}/changes/{change_id}/withdraw|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            "POST /api/{version}/members/{member_id}/changes/{change_id}/reject|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            "POST /api/{version}/members/{member_id}/changes/{change_id}/approve|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/changes/{change_id}/documents/{document_type}|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/changes/{change_id}/documents/{document_id}/remove|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            "GET /api/{version}/members/{member_id}" +
                "/changes/{change_id}/documents/{document_id}/content|{member_id}" to
                resource(ResourceKind.CHANGED_MEMBER),
            "POST /api/{version}/members/{member_id}/changes|{member_id}" to
                resource(ResourceKind.ADMITTED_MEMBER),
            "POST /api/{version}/members/{member_id}" +
                "/changes/{change_id}/documents/{document_id}/remove|{document_id}" to
                resource(ResourceKind.MEMBER_CHANGE_DOCUMENT),
            "GET /api/{version}/members/{member_id}" +
                "/changes/{change_id}/documents/{document_id}/content|{document_id}" to
                resource(ResourceKind.MEMBER_CHANGE_DOCUMENT),
            // Only a batch whose file was made has one to download (#572).
            "GET /api/{version}/payout-batches/{payout_batch_id}/file|{payout_batch_id}" to
                resource(ResourceKind.EXPORTED_PAYOUT_BATCH),
            // A DRAFT account the administrator authored: only a draft reaches the parent check.
            "PATCH /api/{version}/accounting/gl-accounts/{id}|{id}" to
                resource(ResourceKind.DRAFT_GL_ACCOUNT),
            // Only a joint, group or company member holds signatories (#541).
            "PUT /api/{version}/members/{member_id}/signatories|{member_id}" to
                resource(ResourceKind.ENTITY_MEMBER),
            "GET /api/{version}/members/{member_id}/signatories|{member_id}" to
                resource(ResourceKind.ENTITY_MEMBER),
            // The version-free rule: the create-version route refuses a rule with a version in
            // progress (`posting_rule_version_in_progress`) before it reads anything else.
            "POST /api/{version}/accounting/posting-rules/{id}/versions|{id}" to
                resource(ResourceKind.POSTING_RULE_WITHOUT_VERSION),
            // A submission moves its version out of DRAFT, so the submit route takes its own.
            "POST /api/{version}/accounting/posting-rule-versions/{id}/submit|{id}" to
                resource(ResourceKind.SUBMITTABLE_POSTING_RULE_VERSION),
        )

    private fun resource(kind: ResourceKind): PathKind = PathKind.Resource(kind)
}

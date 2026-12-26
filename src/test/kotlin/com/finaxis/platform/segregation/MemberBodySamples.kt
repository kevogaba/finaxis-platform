package com.finaxis.platform.segregation

/** The body samples of the member routes (see [SegregationBodySamples]). */
internal object MemberBodySamples {
    /** Request schema name to its JSON sample. */
    val BODY_SAMPLES: Map<String, String> =
        mapOf(
            "CaptureMemberRequest" to
                """
                {
                  "member_type": "INDIVIDUAL",
                  "home_branch_id": "{{BRANCH}}",
                  "person": {"first_name": "Probe", "last_name": "Probe"}
                }
                """.trimIndent(),
            "AmendMemberRequest" to
                """
                {
                  "row_version": 0,
                  "home_branch_id": "{{BRANCH}}",
                  "person": {"first_name": "Probe", "last_name": "Probe"}
                }
                """.trimIndent(),
            "ReplaceMemberSignatoriesRequest" to
                """
                {
                  "row_version": 0,
                  "mandate_rule": "ANY_ONE",
                  "signatories": [{"member_id": "{{MEMBER}}", "role": "Probe"}]
                }
                """.trimIndent(),
            "RecordConsentRequest" to
                """
                {
                  "purpose": "PROCESSING",
                  "granted": true,
                  "method": "IN_PERSON",
                  "wording_version": "probe-1"
                }
                """.trimIndent(),
            "OpenDataSubjectRequest" to
                """{"member_id": "{{MEMBER}}", "kind": "ACCESS", "due_on": "31-12-2099"}""",
            "CompleteDataSubjectRequest" to """{"outcome_code": "FULFILLED"}""",
            "ApproveErasureRequest" to """{"confirmation": "Probe Probe"}""",
            "RefuseDataSubjectRequest" to """{"reason": "Segregation probe reason."}""",
            "UpdateMemberDocumentRequest" to
                """{"row_version": 0, "expires_on": "01-01-2030"}""",
            "RemoveMemberDocumentRequest" to """{"row_version": 0}""",
            "MemberActRequest" to """{"row_version": 0}""",
            "MemberReasonRequest" to
                """{"row_version": 0, "reason": "Segregation probe reason."}""",
            "SearchMembersRequest" to """{"name": "{{B_MARKER}}"}""",
            "RegisterEmployerRequest" to
                """{"code": "PROBE-EMPLOYER", "name": "Probe", "check_off_code": "PROBE"}""",
            "ChangeEmployerRequest" to """{"row_version": 0, "name": "Probe changed"}""",
            "EmployerVersionRequest" to """{"row_version": 0}""",
            "RejectEmployerRequest" to
                """{"row_version": 0, "reason": "Segregation probe reason."}""",
            "ReplaceMemberEmploymentsRequest" to
                """
                {
                  "row_version": 0,
                  "employments": [{
                    "employer_id": "{{EMPLOYER}}",
                    "payroll_number": "PROBE-1",
                    "from_date": "01-01-2020"
                  }]
                }
                """.trimIndent(),
            "ReplaceMemberIdentifiersRequest" to
                """
                {
                  "row_version": 0,
                  "identifiers": [{"identifier_type": "EMAIL", "value": "probe@example.test"}]
                }
                """.trimIndent(),
            "RecordIdentityVerificationRequest" to
                """
                {
                  "row_version": 0,
                  "outcome": "NOT_VERIFIED",
                  "document_seen": "NATIONAL_ID_CARD"
                }
                """.trimIndent(),
            "ReplaceMemberRelatedPartiesRequest" to
                """
                {
                  "row_version": 0,
                  "related_parties": [
                    {"relation_kind": "NEXT_OF_KIN", "full_name": "Probe", "relationship": "Kin"}
                  ]
                }
                """.trimIndent(),
            "ProposeMemberChangeRequest" to
                """
                {
                  "row_version": 0,
                  "employments": [{
                    "employer_id": "{{EMPLOYER}}",
                    "payroll_number": "PROBE-2",
                    "from_date": "01-01-2020"
                  }]
                }
                """.trimIndent(),
            "KycReviewVersionRequest" to """{"row_version": 0}""",
            "MemberStatusChangeRequest" to
                """{"row_version": 0, "kind": "SUSPEND", "reason": "Segregation probe reason."}""",
            "MemberStatusVersionRequest" to """{"row_version": 0}""",
            "RejectMemberStatusRequest" to
                """{"row_version": 0, "reason": "Segregation probe reason."}""",
            "RequestMemberExitRequest" to
                """{"row_version": 0, "kind": "VOLUNTARY"}""",
            "MemberExitResolutionRequest" to
                """{"row_version": 0, "resolution_reference": "Segregation probe"}""",
            "WithdrawMemberExitRequest" to
                """{"row_version": 0, "reason": "Segregation probe reason."}""",
            "MemberExitVersionRequest" to """{"row_version": 0}""",
            "RejectMemberExitCancellationRequest" to
                """{"row_version": 0, "reason": "Segregation probe reason."}""",
            "AcknowledgementVersionRequest" to """{"row_version": 0}""",
            "ConfirmAcknowledgementRequest" to
                """{"row_version": 0, "code": "000000"}""",
            "MemberImportVersionRequest" to """{"row_version": 0}""",
            "RejectMemberImportRequest" to
                """{"row_version": 0, "reason": "Segregation probe reason."}""",
            "ReturnKycReviewRequest" to
                """{"row_version": 0, "reason": "Segregation probe reason."}""",
            "MemberChangeVersionRequest" to """{"row_version": 0}""",
            "RejectMemberChangeRequest" to
                """{"row_version": 0, "reason": "Segregation probe reason."}""",
            "ApproveMemberChangeRequest" to """{"row_version": 0, "confirmations": []}""",
        )
}

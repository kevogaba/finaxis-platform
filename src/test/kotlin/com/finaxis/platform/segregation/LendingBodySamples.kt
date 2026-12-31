package com.finaxis.platform.segregation

/** The lending request bodies of the segregation suite (#606), added to the main map. */
object LendingBodySamples {
    /** Request schema name to its JSON sample. */
    val SAMPLES: Map<String, String> =
        mapOf(
            "ProposeLoanApprovalPolicyRequest" to
                """
                {
                  "code": "SEGREGATION",
                  "name": "Segregation",
                  "effective_from": "{{TODAY}}",
                  "stages": [
                    {"sequence": 1, "stage_type": "BOARD", "scope": "TENANT", "quorum": 1}
                  ]
                }
                """.trimIndent(),
            "ProposeLoanInsiderRequest" to
                """
                {
                  "member_id": "{{ADMITTED_MEMBER}}",
                  "capacity": "RELATED",
                  "related_to_member_id": "{{CHANGED_MEMBER}}",
                  "relationship": "SPOUSE",
                  "user_account_id": "{{USER}}",
                  "effective_from": "{{TODAY}}"
                }
                """.trimIndent(),
            "EndLoanInsiderRequest" to """{"ends_on": "{{TODAY}}"}""",
            "ProposeCoreCapitalRequest" to
                """
                {"as_of": "{{TODAY}}", "amount": "1000.00", "source_note": "Segregation"}
                """.trimIndent(),
            "LendingReasonRequest" to """{"reason": "Segregation"}""",
        )
}

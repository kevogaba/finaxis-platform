package com.finaxis.platform.segregation

/** The payment request bodies of the segregation suite (#568), added to the main map. */
object PaymentBodySamples {
    /** Request DTO simple name to its body template. */
    val SAMPLES: Map<String, String> =
        mapOf(
            "CreateFileProfileRequest" to
                """
                {
                  "code": "SEG_NEW",
                  "name": "Segregation",
                  "kind": "STATEMENT",
                  "format": "MT940"
                }
                """.trimIndent(),
            "ProposeSettlementAccountRequest" to
                """
                {
                  "code": "SEG_NEW",
                  "name": "Segregation",
                  "kind": "BANK",
                  "branch_id": "{{BRANCH}}",
                  "mapping_set_id": "{{APPROVED_ACCOUNT_MAPPING_SET}}",
                  "statement_profile_id": "{{FILE_PROFILE}}",
                  "payout_profile_id": "{{PAYOUT_FILE_PROFILE}}"
                }
                """.trimIndent(),
            "UpdateSettlementAccountRequest" to
                """
                {
                  "row_version": 0,
                  "name": "Segregation",
                  "statement_profile_id": "{{FILE_PROFILE}}",
                  "payout_profile_id": "{{PAYOUT_FILE_PROFILE}}",
                  "statement_expected": false
                }
                """.trimIndent(),
            "SettlementAccountReasonRequest" to """{"reason": "Segregation"}""",
        )
}

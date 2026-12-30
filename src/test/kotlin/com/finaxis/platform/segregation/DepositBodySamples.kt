package com.finaxis.platform.segregation

/** The deposit request bodies of the segregation suite (#587), added to the main map. */
object DepositBodySamples {
    /** Request schema name to its JSON sample. */
    val SAMPLES: Map<String, String> =
        mapOf(
            "CreateBosaProductRequest" to
                """{"code": "SEG_DEPOSITS", "name": "Segregation"}""",
            "CreateSavingsProductRequest" to
                """
                {"code": "SEG_SAVINGS", "name": "Segregation", "product_type": "ORDINARY"}
                """.trimIndent(),
            "ProposeBosaProductVersionRequest" to
                """
                {
                  "effective_from": "{{TODAY}}",
                  "day_count": "ACTUAL_365",
                  "mapping_set_id": "{{APPROVED_ACCOUNT_MAPPING_SET}}"
                }
                """.trimIndent(),
            "ProposeSavingsProductVersionRequest" to
                """
                {
                  "effective_from": "{{TODAY}}",
                  "day_count": "ACTUAL_365",
                  "interest_payment": "NONE",
                  "dormancy_months": 12,
                  "mapping_set_id": "{{APPROVED_ACCOUNT_MAPPING_SET}}"
                }
                """.trimIndent(),
            "DepositVersionReasonRequest" to """{"reason": "Segregation"}""",
        )
}

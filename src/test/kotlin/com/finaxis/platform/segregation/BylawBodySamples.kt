package com.finaxis.platform.segregation

/** The segregation request bodies of the by-law routes (#534). */
object BylawBodySamples {
    /** Keyed by request schema name, as [SegregationBodySamples] holds them. */
    val SAMPLES: Map<String, String> =
        mapOf(
            "ProposeBylawRequest" to
                """
                {
                  "effective_from": "01-01-2099",
                  "parameters": [
                    {
                      "parameter_key": "entrance_fee",
                      "value": {"amount": "500", "currency": "KES"}
                    },
                    {"parameter_key": "exit_notice_days", "value": 60},
                    {"parameter_key": "dormancy_months", "value": 12},
                    {"parameter_key": "allowed_member_types", "value": ["INDIVIDUAL"]},
                    {
                      "parameter_key": "minimum_share_capital",
                      "value": {"amount": "1000", "currency": "KES"}
                    }
                  ]
                }
                """.trimIndent(),
            "BylawReasonRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
        )
}

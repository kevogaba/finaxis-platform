package com.finaxis.platform.segregation

import com.finaxis.platform.shares.domain.ShareOpeningCsv

/** The share request bodies of the segregation suite (#553 to #562), added to the main map. */
object ShareBodySamples {
    /** Request schema name to its JSON sample. */
    val SAMPLES: Map<String, String> =
        mapOf(
            "CreateShareProductRequest" to
                """
                {"code": "SEG_SHARES", "name": "Segregation", "share_class": "COMPULSORY"}
                """.trimIndent(),
            "ProposeShareProductVersionRequest" to
                """
                {
                  "effective_from": "{{TODAY}}",
                  "par_value": "20.00",
                  "minimum_paid": "1000.00",
                  "transferable": true,
                  "refund_rule": "NEVER",
                  "seizable_on_default": false,
                  "mapping_set_id": "{{APPROVED_ACCOUNT_MAPPING_SET}}"
                }
                """.trimIndent(),
            "RecordShareContributionRequest" to
                """
                {
                  "member_id": "{{CHANGED_MEMBER}}",
                  "share_product_id": "{{SHARE_PRODUCT}}",
                  "amount": "100.00",
                  "receipt_number": "SEG-1"
                }
                """.trimIndent(),
            "RequestShareTransferRequest" to
                """
                {
                  "from_account_id": "{{SHARE_ACCOUNT}}",
                  "to_member_id": "{{MEMBER}}",
                  "amount": "100.00",
                  "reason": "Segregation"
                }
                """.trimIndent(),
            "ApproveShareTransferRequest" to
                """
                {"committee_minute_reference": "SEG-1", "committee_met_on": "{{TODAY}}"}
                """.trimIndent(),
            "StateShareOpeningLinesRequest" to
                """
                {
                  "lines": [
                    {
                      "member_id": "{{CHANGED_MEMBER}}",
                      "share_product_id": "{{SHARE_PRODUCT}}",
                      "amount": "100.00"
                    }
                  ]
                }
                """.trimIndent(),
            // It names members by number, so it carries no id to probe with.
            "ImportShareOpeningsRequest" to
                """
                {
                  "check_only": true,
                  "csv": "${ShareOpeningCsv.HEADER}\nSEG-UNKNOWN,SEG,1.00,\n"
                }
                """.trimIndent(),
            "RejectShareTransferRequest" to """{"reason": "Segregation"}""",
            "RejectShareOffsetRequest" to """{"reason": "Segregation"}""",
            "SubmitDividendRequest" to
                """{"regulator_approval_reference": "SEG-1"}""",
            "DividendPayoutRouteRequest" to """{"route": "PAYABLE"}""",
            "DividendReasonRequest" to """{"reason": "Segregation"}""",
            "DeclareDividendRequest" to
                """
                {
                  "appropriation_id": "{{SURPLUS_APPROPRIATION}}",
                  "rates": [{"share_product_id": "{{SHARE_PRODUCT}}", "rate_percent": "5"}]
                }
                """.trimIndent(),
            "SetDividendRatesRequest" to
                """
                {"rates": [{"share_product_id": "{{SHARE_PRODUCT}}", "rate_percent": "5"}]}
                """.trimIndent(),
            "ShareReversalReasonRequest" to """{"reason": "Segregation"}""",
            "ShareVersionReasonRequest" to """{"reason": "Segregation"}""",
        )
}

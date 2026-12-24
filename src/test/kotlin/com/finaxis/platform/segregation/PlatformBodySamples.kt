package com.finaxis.platform.segregation

/** The bodies of the platform routes, apart from the tenant routes' to keep each file small. */
object PlatformBodySamples {
    /**
     * The request bodies of the platform routes (review item 3). A valid body is what lets a tenant
     * token reach its `@PreAuthorize` gate: a body the validator refuses answers `400` first, which
     * proves nothing about the gate. The values name no tenant: a platform route's path ids are
     * unknown uuids (lenient, `PlatformRouteProbe`). Merged into
     * [SegregationBodySamples.BODY_SAMPLES].
     */
    val BODY_SAMPLES: Map<String, String> =
        mapOf(
            "ProposePackVersionRequest" to
                """
                {
                  "effective_from": "01-01-2099",
                  "change_summary": "Segregation probe change",
                  "parameters": [
                    {
                      "parameter_key": "liquidity_ratio",
                      "value": 0.2,
                      "source_citation": "Segregation probe citation"
                    }
                  ]
                }
                """.trimIndent(),
            "AmendPackVersionRequest" to
                """
                {
                  "parameters": [
                    {
                      "parameter_key": "liquidity_ratio",
                      "value": 0.3,
                      "source_citation": "Segregation probe citation"
                    }
                  ]
                }
                """.trimIndent(),
            "RegulatoryReasonRequest" to """{"reason": "Segregation probe reason."}""",
            "RequestRegulatoryBindingRequest" to
                """{"regulatory_pack_code": "KE-SASRA-NWDT", "effective_from": "01-01-2099"}""",
            "SuspendUserRequest" to """{"reason": "Segregation probe reason."}""",
            "ReactivateUserRequest" to """{"reason": "Segregation probe reason."}""",
            "DeactivateUserRequest" to """{"reason": "Segregation probe reason."}""",
            "UpdateUserProfileRequest" to """{"display_name": "Segregation probe"}""",
            "CreateTenantDraftRequest" to
                """
                {
                  "tenant_code": "seg-probe",
                  "display_name": "Segregation probe",
                  "country_code": "KE",
                  "base_currency_code": "KES",
                  "timezone": "Africa/Nairobi",
                  "admin": {
                    "email": "segregation.probe@example.com",
                    "username": "segregation-probe",
                    "display_name": "Segregation probe",
                    "phone_e164": "+254700000000",
                    "send_application_invite": false
                  }
                }
                """.trimIndent(),
            "AmendTenantDraftRequest" to
                """
                {
                  "tenant_code": "seg-probe",
                  "display_name": "Segregation probe",
                  "country_code": "KE",
                  "base_currency_code": "KES",
                  "timezone": "Africa/Nairobi"
                }
                """.trimIndent(),
            "ApproveTenantRequest" to """{"reason": "Segregation probe reason."}""",
            "RejectTenantRequest" to """{"reason": "Segregation probe reason."}""",
            "ReturnTenantRequest" to """{"reason": "Segregation probe reason."}""",
            "SuspendTenantRequest" to """{"reason": "Segregation probe reason."}""",
            "ReactivateTenantRequest" to """{"reason": "Segregation probe reason."}""",
            "DeprovisionTenantRequest" to """{"reason": "Segregation probe reason."}""",
            "CreateMarketHolidayRequest" to
                """
                {
                  "market_code": "KE",
                  "holiday_date": "25-12-2098",
                  "name": "Segregation probe holiday",
                  "source_citation": "Segregation probe citation"
                }
                """.trimIndent(),
            "RenameMarketHolidayRequest" to """{"name": "Segregation probe holiday"}""",
            "CreateOrUpdateTenantSettingRequest" to """{"value": "Segregation probe value"}""",
            "DeactivateTenantSettingRequest" to """{"reason": "Segregation probe reason."}""",
            "DataKeyReasonRequest" to """{"reason": "Segregation probe reason."}""",
            "RerunFailedJobRequest" to """{"reason": "Segregation probe reason."}""",
            "RerunFailedJobsRequest" to
                """{"kind": "SegregationProbe", "reason": "Segregation probe reason."}""",
        )
}

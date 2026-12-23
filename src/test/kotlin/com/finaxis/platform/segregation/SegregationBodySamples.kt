package com.finaxis.platform.segregation

/**
 * The request bodies the segregation probes send (#514, decision K, review items 1 and 3): one
 * sample per request schema, its uuid fields as `"{{KIND}}"` placeholders, and the extra samples a
 * route with two subjects needs. [SegregationRegistry] exposes them; the rule test checks them
 * against the OpenAPI document.
 */
object SegregationBodySamples {
    /**
     * The request bodies of the platform routes (review item 3). A valid body is what lets a tenant
     * token reach its `@PreAuthorize` gate: a body the validator refuses answers `400` first, which
     * proves nothing about the gate. The values name no tenant: a platform route's path ids are
     * unknown uuids (lenient, `PlatformRouteProbe`). Merged into [BODY_SAMPLES].
     */
    private val PLATFORM_BODY_SAMPLES: Map<String, String> =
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
        )

    /**
     * Request schema name to a JSON template whose uuid fields are `"{{KIND}}"` placeholders. A
     * template is the body a probe sends; a route with a required body and no template answers
     * `400` `validation_failed` to both halves of a probe pair, which is not exercised. The branch
     * mutations below carry the required reason and no identifier, so their path probe is the
     * only one that varies.
     */
    val BODY_SAMPLES: Map<String, String> =
        mapOf(
            "UpdateBranchRequest" to
                """
                {
                  "branch_name": "Segregation probe branch",
                  "parent_branch_id": "{{BRANCH}}"
                }
                """.trimIndent(),
            "ReturnBranchRequest" to """{"reason": "Segregation probe reason."}""",
            "SuspendBranchRequest" to """{"reason": "Segregation probe reason."}""",
            "CloseBranchRequest" to """{"reason": "Segregation probe reason."}""",
            "DiscardBranchRequest" to """{"reason": "Segregation probe reason."}""",
            "UpdateGlAccountRequest" to
                """
                {
                  "name": "Segregation probe account",
                  "parent_account_id": "{{EXPENSE_ACCOUNT}}"
                }
                """.trimIndent(),
            "AmendManualJournalRequest" to
                """
                {
                  "row_version": 0,
                  "title": "Segregation probe title",
                  "narrative": "Segregation probe narrative",
                  "branch_id": "{{BRANCH}}",
                  "transaction_date": "01-01-2000",
                  "value_date": "01-01-2000",
                  "posting_date": "01-01-2000",
                  "lines": [
                    {
                      "side": "DEBIT",
                      "account_id": "{{GL_ACCOUNT}}",
                      "amount": "1.00",
                      "currency_code": "KES"
                    },
                    {
                      "side": "CREDIT",
                      "account_id": "{{EXPENSE_ACCOUNT}}",
                      "amount": "1.00",
                      "currency_code": "KES"
                    }
                  ]
                }
                """.trimIndent(),
            "AmendPostingRuleVersionRequest" to
                """
                {
                  "row_version": 0,
                  "description": "Segregation probe description",
                  "legs": [
                    {
                      "side": "DEBIT",
                      "account_id": "{{GL_ACCOUNT}}",
                      "amount_source": "PRINCIPAL"
                    },
                    {
                      "side": "CREDIT",
                      "account_id": "{{EXPENSE_ACCOUNT}}",
                      "amount_source": "PRINCIPAL"
                    }
                  ]
                }
                """.trimIndent(),
            "UpdateMembershipRequest" to
                """
                {
                  "membership_type": "STAFF",
                  "primary_branch_id": "{{BRANCH}}"
                }
                """.trimIndent(),
            "UpdateRoleRequest" to
                """
                {
                  "role_name": "Segregation probe role"
                }
                """.trimIndent(),
            "BalanceWatchReasonRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            // The template id is global reference data, so no tenant's id can stand in it.
            "RequestChartTemplateAdoptionRequest" to """{"language_code": "en"}""",
            "ChartTemplateAdoptionReasonRequest" to
                """{"reason": "Segregation probe reason."}""",
            "CreateAccountMappingSetRequest" to
                """
                {
                  "code": "SEGREGATION-PROBE",
                  "name": "Segregation probe mapping set",
                  "mappings": [
                    {
                      "account_role": "CASH",
                      "account_id": "{{GL_ACCOUNT}}"
                    }
                  ]
                }
                """.trimIndent(),
            "AmendAccountMappingSetRequest" to
                """
                {
                  "row_version": 0,
                  "name": "Segregation probe mapping set",
                  "description": "Segregation probe description"
                }
                """.trimIndent(),
            "AccountMappingReasonRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "ReplaceClassificationsRequest" to
                """
                {
                  "classifications": []
                }
                """.trimIndent(),
            "RunReconciliationRequest" to
                """
                {
                  "as_of_date": "01-01-2000",
                  "branch_id": "{{BRANCH}}"
                }
                """.trimIndent(),
            "ExchangeRateReasonRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "FiscalPeriodReasonRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "FiscalPeriodCloseActRequest" to
                """
                {
                  "reason": "Segregation probe reason.",
                  "close_before_period_end": false
                }
                """.trimIndent(),
            "AddFiscalPeriodRequest" to
                """
                {
                  "name": "Segregation probe period",
                  "start_date": "01-01-2000",
                  "end_date": "31-01-2000"
                }
                """.trimIndent(),
            "RunFxRevaluationRequest" to
                """
                {
                  "fiscal_period_id": "{{FISCAL_PERIOD}}"
                }
                """.trimIndent(),
            "CreateGlAccountRequest" to
                """
                {
                  "code": "9999",
                  "name": "Segregation probe account",
                  "account_class": "ASSET",
                  "usage": "POSTABLE",
                  "parent_account_id": "{{GL_ACCOUNT}}"
                }
                """.trimIndent(),
            "GlAccountTransitionRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "ReverseJournalRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "CreateManualJournalRequest" to
                """
                {
                  "title": "Segregation probe title",
                  "narrative": "Segregation probe narrative",
                  "branch_id": "{{BRANCH}}",
                  "transaction_date": "01-01-2000",
                  "value_date": "01-01-2000",
                  "posting_date": "01-01-2000",
                  "lines": [
                    {
                      "side": "DEBIT",
                      "account_id": "{{GL_ACCOUNT}}",
                      "amount": "1.00",
                      "currency_code": "KES"
                    },
                    {
                      "side": "CREDIT",
                      "account_id": "{{EXPENSE_ACCOUNT}}",
                      "amount": "1.00",
                      "currency_code": "KES"
                    }
                  ]
                }
                """.trimIndent(),
            "ManualJournalTransitionRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "PostingRuleTransitionRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "PostingRuleDryRunRequest" to
                """
                {
                  "event_code": "SEGREGATION_PROBE",
                  "posting_date": "{{TODAY}}",
                  "facts": [
                    {
                      "code": "PRINCIPAL",
                      "amount": "1.00",
                      "currency_code": "KES",
                      "branch_id": "{{BRANCH}}"
                    }
                  ],
                  "mapping_set_id": "{{APPROVED_ACCOUNT_MAPPING_SET}}"
                }
                """.trimIndent(),
            "PreviewPostingRuleVersionRequest" to
                """
                {
                  "facts": [
                    {
                      "code": "PRINCIPAL",
                      "amount": "1.00",
                      "currency_code": "KES",
                      "branch_id": "{{BRANCH}}"
                    }
                  ],
                  "mode": "STRICT",
                  "mapping_set_id": "{{APPROVED_ACCOUNT_MAPPING_SET}}"
                }
                """.trimIndent(),
            "RetirePostingRuleVersionRequest" to
                """
                {
                  "reason": "Segregation probe reason.",
                  "effective_to": "31-12-2099"
                }
                """.trimIndent(),
            "SubmitPostingRuleVersionRequest" to
                """
                {
                  "preview_facts": [
                    {
                      "code": "PRINCIPAL",
                      "amount": "1.00",
                      "currency_code": "KES",
                      "branch_id": "{{BRANCH}}"
                    }
                  ],
                  "mapping_set_id": "{{APPROVED_ACCOUNT_MAPPING_SET}}"
                }
                """.trimIndent(),
            "CreatePostingRuleVersionRequest" to
                """
                {
                  "effective_from": "01-01-2099",
                  "description": "Segregation probe version",
                  "legs": [
                    {
                      "side": "DEBIT",
                      "account_id": "{{GL_ACCOUNT}}",
                      "amount_source": "PRINCIPAL"
                    },
                    {
                      "side": "CREDIT",
                      "account_id": "{{EXPENSE_ACCOUNT}}",
                      "amount_source": "PRINCIPAL"
                    }
                  ]
                }
                """.trimIndent(),
            "ResolveReconciliationRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "CreateBranchRequest" to
                """
                {
                  "branch_code": "SEG-PROBE",
                  "branch_name": "Segregation probe branch",
                  "branch_type": "HEAD_OFFICE",
                  "parent_branch_id": "{{BRANCH}}",
                  "timezone": "Africa/Nairobi"
                }
                """.trimIndent(),
            "ActivateBranchRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "ReactivateBranchRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "SubmitBranchRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "ProposeAuthorityLimitRequest" to
                """
                {
                  "subject_type": "ROLE",
                  "role_id": "{{ROLE}}",
                  "operation_class": "JOURNAL_APPROVE",
                  "currency_code": "KES",
                  "max_amount": "1000.000000",
                  "effective_from": "01-01-2000",
                  "effective_to": "31-12-2099"
                }
                """.trimIndent(),
            "AuthorityLimitReasonRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "AssignBranchRequest" to
                """
                {
                  "user_id": "{{USER}}",
                  "branch_id": "{{BRANCH}}",
                  "assignment_type": "VIEW"
                }
                """.trimIndent(),
            "ProposeClosureRequest" to
                """
                {
                  "branch_id": "{{BRANCH}}",
                  "closure_date": "01-01-2099",
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "ClosureReasonRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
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
            "ActivateMembershipRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "SuspendMembershipRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "ReactivateMembershipRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "RevokeMembershipRequest" to
                """
                {
                  "reason": "Segregation probe reason."
                }
                """.trimIndent(),
            "AssignRoleRequest" to
                """
                {
                  "user_id": "{{USER}}",
                  "role_id": "{{ROLE}}",
                  "scope_type": "TENANT"
                }
                """.trimIndent(),
            "AssignPermissionRequest" to
                """
                {
                  "permission_code": "branch.view"
                }
                """.trimIndent(),
            "InviteUserRequest" to
                """
                {
                  "email": "segregation.probe@example.com",
                  "username": "segregation-probe",
                  "display_name": "Segregation probe",
                  "membership_type": "STAFF",
                  "primary_branch_id": "{{BRANCH}}",
                  "branch_assignments": [
                    {
                      "branch_id": "{{BRANCH}}",
                      "assignment_type": "VIEW"
                    }
                  ],
                  "role_assignments": [
                    {
                      "role_id": "{{ROLE}}",
                      "scope_type": "TENANT"
                    }
                  ]
                }
                """.trimIndent(),
        ) + PLATFORM_BODY_SAMPLES + OpeningBodySamples.SAMPLES +
            AppropriationBodySamples.SAMPLES + BylawBodySamples.SAMPLES +
            ShareBodySamples.SAMPLES

    /**
     * A second request body for a route whose schema names more than one subject (review item 1):
     * `ProposeAuthorityLimitRequest` takes a role or a user, never both, so the user subject is
     * sampled here and the role subject by [BODY_SAMPLES]. Each template is probed as a shape of
     * its own route, and the route's path and query probes are made once, with the first.
     */
    val BODY_SAMPLE_VARIANTS: Map<String, List<String>> =
        mapOf(
            // The amend's mappings name an account: the account is B's in the probe, so the account
            // lookup of an amend is probed. The name-only sample stays the primary shape.
            ACCOUNT_MAPPING_AMEND_ROUTE to
                listOf(
                    """
                    {
                      "row_version": 0,
                      "mappings": [
                        {
                          "account_role": "CASH",
                          "account_id": "{{GL_ACCOUNT}}"
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
            // A branch-scoped role assignment names a branch: the branch is B's in the probe, so
            // the branch-scope lookup of a role assignment is probed (review item 2).
            ROLE_ASSIGNMENTS_ROUTE to
                listOf(
                    """
                    {
                      "user_id": "{{USER}}",
                      "role_id": "{{ROLE}}",
                      "scope_type": "BRANCH",
                      "branch_id": "{{BRANCH}}"
                    }
                    """.trimIndent(),
                ),
            INVITE_USER_ROUTE to
                listOf(
                    """
                    {
                      "email": "segregation.probe@example.com",
                      "username": "segregation-probe",
                      "display_name": "Segregation probe",
                      "membership_type": "STAFF",
                      "primary_branch_id": "{{BRANCH}}",
                      "branch_assignments": [
                        {
                          "branch_id": "{{BRANCH}}",
                          "assignment_type": "VIEW"
                        }
                      ],
                      "role_assignments": [
                        {
                          "role_id": "{{ROLE}}",
                          "scope_type": "BRANCH",
                          "branch_id": "{{BRANCH}}"
                        }
                      ]
                    }
                    """.trimIndent(),
                ),
            AUTHORITY_LIMITS_ROUTE to
                listOf(
                    """
                    {
                      "subject_type": "USER",
                      "user_id": "{{USER}}",
                      "operation_class": "JOURNAL_APPROVE",
                      "currency_code": "KES",
                      "max_amount": "1000.000000",
                      "effective_from": "01-01-2000",
                      "effective_to": "31-12-2099"
                    }
                    """.trimIndent(),
                ),
        )

    /** The route key of the authority limit proposal, the route with two subject samples. */
    private const val AUTHORITY_LIMITS_ROUTE = "POST /api/{version}/tenant/authority-limits"
    private const val ROLE_ASSIGNMENTS_ROUTE = "POST /api/{version}/tenant/role-assignments"
    private const val ACCOUNT_MAPPING_AMEND_ROUTE =
        "PATCH /api/{version}/accounting/account-mapping-sets/{id}"
    private const val INVITE_USER_ROUTE = "POST /api/{version}/tenant/users"
}

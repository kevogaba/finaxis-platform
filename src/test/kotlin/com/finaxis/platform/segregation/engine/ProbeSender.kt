package com.finaxis.platform.segregation.engine

import com.finaxis.platform.common.id.uuidV7
import com.finaxis.platform.common.web.idempotency.IdempotencyKeyFilter
import com.finaxis.platform.iam.application.context.AppPrincipalAuthenticationToken
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import tools.jackson.databind.json.JsonMapper

/**
 * One answer the probes received: its status, its content type, its
 * [ResponseNormaliser.CONTENT_HEADERS] and its body text.
 */
data class Exchange(
    val status: Int,
    val contentType: String?,
    val headers: Map<String, String>,
    val body: String,
)

/**
 * Sends one [ProbeCall] through MockMvc as a token (#514, decision M): a fresh `Idempotency-Key`
 * on every non-GET, JSON when a body is sent, and the not-exercised rule of decision L.
 */
class ProbeSender(
    private val mockMvc: MockMvc,
    private val mapper: JsonMapper,
) {
    /** The answer to [call] made with [token]. */
    fun send(
        call: ProbeCall,
        token: AppPrincipalAuthenticationToken,
    ): Exchange {
        val builder =
            MockMvcRequestBuilders
                .request(call.method, call.uri)
                .with(authentication(token))
                .accept(MediaType.ALL)
        if (call.method != HttpMethod.GET) {
            builder.header(IdempotencyKeyFilter.IDEMPOTENCY_KEY_HEADER, uuidV7().toString())
        }
        call.body?.let { builder.contentType(call.contentType).content(it) }
        val finished = completed(mockMvc.perform(builder).andReturn())
        val response = finished.response
        return Exchange(
            status = response.status,
            contentType = response.contentType,
            headers = contentHeadersOf(response),
            body = response.contentAsString,
        )
    }

    /**
     * The answer once a streamed response is complete. A `StreamingResponseBody` (the audit export)
     * starts async: its body is written by the async dispatch, which is read here, so a probe never
     * judges an empty body (a silent pass).
     */
    private fun completed(result: MvcResult): MvcResult {
        if (!result.request.isAsyncStarted) return result
        result.asyncResult
        return mockMvc.perform(asyncDispatch(result)).andReturn()
    }

    private fun contentHeadersOf(response: MockHttpServletResponse): Map<String, String> =
        response.headerNames
            .map { it.lowercase() }
            .filter { it in ResponseNormaliser.CONTENT_HEADERS }
            .associateWith { response.getHeader(it).orEmpty() }

    /**
     * Whether [answer] to an unknown id proves nothing about segregation (decision L): a `400`
     * `validation_failed` or `invalid_parameter`, a `403` `forbidden` or a context code, a `405`
     * or a `415`. A `409` or `422` proves nothing too, unless it is a reference lookup
     * ([isReferenceLookup]): a refusal of a conflict or a state (a version in progress, a postable
     * account) is answered before the identifier is looked up, so it says nothing of the
     * identifier (review item 2). A `404` is the lookup itself and is never not-exercised.
     */
    fun isNotExercised(answer: Exchange): Boolean =
        when (answer.status) {
            METHOD_NOT_ALLOWED, UNSUPPORTED_MEDIA_TYPE -> true
            BAD_REQUEST -> problemCode(answer) in BAD_REQUEST_CODES
            FORBIDDEN -> problemCode(answer) in FORBIDDEN_CODES
            CONFLICT, UNPROCESSABLE -> !isReferenceLookup(answer)
            else -> false
        }

    /**
     * Whether [answer] is a refusal of a reference the request names, by its problem code
     * ([REFERENCE_LOOKUP_CODES]) or by its code and detail together ([REFERENCE_LOOKUP_REFUSALS]).
     */
    fun isReferenceLookup(answer: Exchange): Boolean = referenceLookupOf(answer) != null

    /**
     * The registry entry an [answer] matches as a reference lookup: its code, or `code: detail`
     * for a pair; null when it matches neither. Recorded on each probe so the sweep can prove every
     * entry is observed (see [ProbeResult.lookup]).
     */
    fun referenceLookupOf(answer: Exchange): String? {
        val code = problemCode(answer)
        val refusal = answer.status == CONFLICT || answer.status == UNPROCESSABLE
        val pair = if (code == null) null else problemDetail(answer)?.let { code to it }
        return when {
            code == null || !refusal -> null
            code in REFERENCE_LOOKUP_CODES -> code
            pair != null && pair in REFERENCE_LOOKUP_REFUSALS -> "$code: ${pair.second}"
            else -> null
        }
    }

    /** The `detail` of [answer]'s problem body, if it is one. */
    fun problemDetail(answer: Exchange): String? =
        ResponseNormaliser.problemField(answer.body, "detail", mapper)

    /** The normalised text of [answer], with [probeValue] replaced (decision L). */
    fun normalised(
        answer: Exchange,
        probeValue: String,
    ): String = ResponseNormaliser.normalise(answer, probeValue, mapper)

    /** The text of [answer] that the foreign-data oracle reads (see [ResponseNormaliser]). */
    fun visible(answer: Exchange): String =
        ResponseNormaliser.visibleText(answer.contentType, answer.headers, answer.body, mapper)

    /** The `code` of [answer]'s problem body, if it is one. */
    fun problemCode(answer: Exchange): String? = ResponseNormaliser.problemCode(answer.body, mapper)

    internal companion object {
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val CONFLICT = 409
        const val METHOD_NOT_ALLOWED = 405
        const val UNPROCESSABLE = 422
        const val UNSUPPORTED_MEDIA_TYPE = 415

        /**
         * The `409` and `422` problem codes that name a reference lookup of the request on their
         * own: the referenced id (a branch, an account, a user) is looked up in the caller's
         * tenant before anything else, so the refusal of another tenant's id is the same refusal an
         * unknown id gets, and the code proves the lookup. Each code is one a service raises only
         * for a reference. Codes that a generic `invalid_operation` also carries, for a reference
         * and for other refusals, are in [REFERENCE_LOOKUP_REFUSALS] by their detail instead. Every
         * entry must be observed by the full sweep (`TenantSegregationSuiteTests`, a stale entry
         * fails).
         */
        val REFERENCE_LOOKUP_CODES =
            setOf(
                "accounting.branch_not_in_organisation",
                "creditrisk.member_not_found",
                "deposits.hold_account_unknown",
                "deposits.product_unknown",
                "iam.authority_limit_user_not_member",
                "lending.changed_loan_invalid",
                "lending.offset_not_waiting",
                "lending.opening_product_unknown",
                "lending.product_not_found",
                "payments.reconciliation_journal_unknown",
                "payments.reconciliation_record_unknown",
                "payments.teller_approval_unknown",
                "payments.checkoff_receipt_invalid",
                "payments.checkoff_unpaid_invalid",
                "shares.dividend_not_appropriated",
                "shares.dividend_product_unknown",
                "shares.opening_product_unknown",
                "shares.transferee_unknown",
            )

        /**
         * The `409` and `422` (code, detail) pairs that name a reference lookup: a generic code
         * such as `invalid_operation` is also raised for refusals that are no lookup, so only its
         * detail tells them apart. The details are the message constants of the production
         * services, copied here word for word (a change of wording fails the stale check, not
         * silently).
         */
        val REFERENCE_LOOKUP_REFUSALS: Set<Pair<String, String>> =
            setOf(
                // UserProvisioningValidation.BRANCH_REFERENCE_DETAIL: an invitation's branch.
                "invalid_operation" to
                    "A branch in the request was not found or is not active in the organisation.",
                // UserProvisioningValidation.ROLE_REFERENCE_DETAIL: an invitation's role.
                "invalid_operation" to
                    "A role in the request was not found or is not active in the organisation.",
                // PostingErrorCodes.ACCOUNT_NOT_POSTABLE, the "does not exist" refusals of a manual
                // journal's line and of a posting rule's leg. The "not postable" refusals of the
                // same code name the account's own code, so only these fixed details are lookups:
                // a state refusal of an account that exists is no proof of the lookup.
                "accounting.account_not_postable" to
                    "A line names a general-ledger account that does not exist.",
                "accounting.account_not_postable" to
                    "A leg names a general-ledger account that does not exist.",
            )

        val BAD_REQUEST_CODES = setOf("validation_failed", "invalid_parameter")
        val FORBIDDEN_CODES =
            setOf(
                "forbidden",
                "tenant_context_required",
                "platform_context_required",
                "invalid_active_tenant_context",
                "context_token",
                "context_header",
            )
    }
}

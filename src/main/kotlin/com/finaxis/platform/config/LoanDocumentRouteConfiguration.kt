package com.finaxis.platform.config

import com.finaxis.platform.common.documents.DocumentContentType
import com.finaxis.platform.common.web.idempotency.RawBodyRoute
import com.finaxis.platform.common.web.versioning.ApiPaths
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The upload of a loan application's file takes the file as its body (#608). Declared here, not in
 * the web adapter, which depends on no bean that is not a service.
 */
@Configuration(proxyBeanMethods = false)
class LoanDocumentRouteConfiguration {
    /** Gives the upload its own size limit and hashes its bytes, not JSON. */
    @Bean
    fun loanDocumentUploadRoute(): RawBodyRoute =
        RawBodyRoute(
            method = "POST",
            pathPattern =
                "/api/{version}${ApiPaths.Routes.LOAN_APPLICATIONS}/{loan_application_id}" +
                    "/documents/{document_type}",
            maxBytes = DocumentContentType.MAXIMUM_SIZE_BYTES,
        )

    /** The same for the signed agreement that accepts an offer (#610). */
    @Bean
    fun loanAcceptanceRoute(): RawBodyRoute =
        RawBodyRoute(
            method = "POST",
            pathPattern =
                "/api/{version}${ApiPaths.Routes.LOAN_APPLICATIONS}/{loan_application_id}" +
                    "/acceptance",
            maxBytes = DocumentContentType.MAXIMUM_SIZE_BYTES,
        )
}

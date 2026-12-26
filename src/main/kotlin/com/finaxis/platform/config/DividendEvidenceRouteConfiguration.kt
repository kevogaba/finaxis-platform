package com.finaxis.platform.config

import com.finaxis.platform.common.documents.DocumentContentType
import com.finaxis.platform.common.web.idempotency.RawBodyRoute
import com.finaxis.platform.common.web.versioning.ApiPaths
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * The statement of capital behind a dividend is uploaded as the body (#562), as a member document
 * is ([MemberDocumentRouteConfiguration]).
 */
@Configuration(proxyBeanMethods = false)
class DividendEvidenceRouteConfiguration {
    /** Gives the upload its own size limit and hashes its bytes, not JSON. */
    @Bean
    fun dividendEvidenceUploadRoute(): RawBodyRoute =
        RawBodyRoute(
            method = "POST",
            pathPattern =
                "/api/{version}${ApiPaths.Routes.DIVIDEND_DECLARATIONS}" +
                    "/{dividend_declaration_id}/capital-evidence",
            maxBytes = DocumentContentType.MAXIMUM_SIZE_BYTES,
        )
}

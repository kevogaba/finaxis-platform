package com.finaxis.platform.config

import com.finaxis.platform.common.documents.DocumentContentType
import com.finaxis.platform.common.web.idempotency.RawBodyRoute
import com.finaxis.platform.common.web.versioning.ApiPaths
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/** Declares the upload of a statement as a raw-body route (#571): its body is the file itself. */
@Configuration(proxyBeanMethods = false)
class StatementRouteConfiguration {
    /** Gives the upload its own size limit and hashes its bytes, not JSON. */
    @Bean
    fun statementUploadRoute(): RawBodyRoute =
        RawBodyRoute(
            method = "POST",
            pathPattern =
                "/api/{version}${ApiPaths.Routes.SETTLEMENT_ACCOUNTS}" +
                    "/{settlement_account_id}/statement-imports",
            maxBytes = DocumentContentType.DATA_FILE.maximumSizeBytes,
        )
}

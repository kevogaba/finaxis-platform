package com.finaxis.platform.common.web.api

import org.springframework.context.annotation.Configuration
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

/**
 * Serves the OpenAPI document at `/v3/api-docs.json` as well, the same bytes as `/v3/api-docs`.
 *
 * Springdoc registers the JSON document at `/v3/api-docs` and the YAML one at
 * `/v3/api-docs.yaml`, and nothing at `.json`, although API tooling and the download links of
 * documentation UIs conventionally ask for it. A forward keeps one implementation, and the
 * security chain gates the alias exactly as it gates the document ([DOCUMENT_JSON_ALIAS] is in
 * its document path list), so the finaxis.security.api-docs switches govern it too.
 *
 * Written as a bean because no springdoc property publishes a second path for the JSON document
 * (`springdoc.api-docs.path` moves the one path; it does not add another), see
 * docs/development/configuration-properties.md.
 */
@Configuration(proxyBeanMethods = false)
class ApiDocsJsonAliasConfiguration : WebMvcConfigurer {
    override fun addViewControllers(registry: ViewControllerRegistry) {
        registry.addViewController(DOCUMENT_JSON_ALIAS).setViewName("forward:/v3/api-docs")
    }

    /** Constants shared with the security chain. */
    companion object {
        /** The alias path, shared with the security chain's document path list. */
        const val DOCUMENT_JSON_ALIAS = "/v3/api-docs.json"
    }
}

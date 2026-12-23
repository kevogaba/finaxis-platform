package com.finaxis.platform

import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.test.context.DynamicPropertyRegistrar

/** Points `finaxis.documents` at the suite's shared SeaweedFS. Only document tests import it. */
@TestConfiguration(proxyBeanMethods = false)
class DocumentStorageTestConfiguration {
    @Bean
    fun documentStorageProperties(): DynamicPropertyRegistrar =
        DynamicPropertyRegistrar { registry ->
            registry.add("finaxis.documents.endpoint") { SharedTestContainers.s3Endpoint }
        }
}

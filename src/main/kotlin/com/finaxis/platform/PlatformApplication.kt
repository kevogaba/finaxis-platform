package com.finaxis.platform

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication

/**
 * Spring Boot entry point for the Finaxis platform service.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
class PlatformApplication

// runApplication only offers a vararg API; the array is copied once at startup.

/**
 * Starts the Finaxis platform application.
 */
@Suppress("SpreadOperator")
fun main(args: Array<String>) {
    runApplication<PlatformApplication>(*args)
}

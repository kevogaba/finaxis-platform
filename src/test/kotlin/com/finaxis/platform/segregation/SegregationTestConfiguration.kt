package com.finaxis.platform.segregation

import com.finaxis.platform.DocumentStorageTestConfiguration
import com.finaxis.platform.PostgresTestConfiguration
import com.finaxis.platform.segregation.planted.PlantedLeakController
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Import

/**
 * The one configuration every tenant-segregation test shares (ADR 0060 D11; #514 decision I).
 *
 * It imports [PostgresTestConfiguration], so the suite's context has a database of its own on the
 * shared server, and every segregation class names this configuration, so they all reuse one
 * cached context. It also imports the planted leak controller (decision P), which only this context
 * holds: the production inventory never sees it. It also points the document store at the shared
 * SeaweedFS, since the seeder uploads a member document and its content route reads it. Every segregation class carries [SegregationTest],
 * which holds the rest of the shared annotations.
 */
@TestConfiguration(proxyBeanMethods = false)
@Import(
    PostgresTestConfiguration::class,
    DocumentStorageTestConfiguration::class,
    PlantedLeakController::class,
)
class SegregationTestConfiguration

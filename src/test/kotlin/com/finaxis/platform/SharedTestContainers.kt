package com.finaxis.platform

import org.jooq.DSLContext
import org.jooq.SQLDialect
import org.jooq.impl.DSL
import org.jooq.impl.DefaultConfiguration
import org.springframework.boot.flyway.autoconfigure.FlywayConnectionDetails
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails
import org.springframework.boot.jooq.autoconfigure.ExceptionTranslatorExecuteListener
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.test.context.DynamicPropertyRegistrar
import org.springframework.transaction.PlatformTransactionManager
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.grafana.LgtmStackContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * The PostgreSQL and Grafana LGTM servers the test suite runs against: one of each per
 * test JVM, started on first use and reaped by Testcontainers' Ryuk when the JVM exits.
 *
 * The suite builds roughly forty distinct Spring contexts. Declared as `@Bean`s, every one of them
 * started - and on eviction stopped - its own containers, so a full run paid for forty-odd
 * PostgreSQL boots and a multi-minute-ceiling LGTM boot per observability context, and the cached
 * contexts kept all of those servers running at once.
 *
 * Sharing the server does not share the data. Each context still gets what a fresh container gave
 * it, from [newDatabase]: an empty database of its own on the shared PostgreSQL server, migrated by
 * the context's own Flyway exactly as before. No test reads another database's rows, and advisory
 * locks are database-scoped. The `pg_stat_activity`/`pg_locks` probes are server-wide views, but
 * each looks only for backends blocked by its own test's transactions (by pid, by
 * `current_database()`, or on an advisory key only that test contends), and tests in one JVM run
 * one at a time, so no other database has such a backend while a probe runs. Forks each start
 * their own servers.
 *
 * Redis stays a container per context (see [PostgresTestConfiguration]): it starts in about a
 * second, and the rate limiter takes its database index from `spring.data.redis.database` rather
 * than the connection details, so a shared server could not keep two contexts' buckets apart.
 *
 * LGTM carries no per-context state anything asserts on; it is shared as it is.
 *
 * Two PostgreSQL roles, as in a deployment (`V42`, `docs/operations/coolify-deployment.md`): each
 * context's Flyway migrates as the server's superuser, which therefore owns every table, and the
 * application's pool connects as [APP_LOGIN_ROLE], a login member of the non-owner group role
 * [APP_ROLE] that `V42` grants. A fixture that needs what the application may not do - an `UPDATE`
 * of a journal row, DDL, `session_replication_role` - takes [IsolatedPostgresDatabase.ownerDsl].
 */
object SharedTestContainers {
    /**
     * Each cached context holds a full Hikari pool (ten connections) open on its own database, and
     * about forty contexts can be cached at once; PostgreSQL's default of 100 would refuse the
     * fourth or fifth context. `fsync=off` restates Testcontainers' own default, which a custom
     * command replaces.
     */
    private const val MAX_CONNECTIONS = 1000

    /**
     * The non-owner group role `V42` grants, named by `spring.flyway.placeholders.app-role`
     * (`application.yaml`'s default). Roles are server-wide, so it is created once per server,
     * before any context migrates, as an operator creates it before a deployment's first `V42`.
     */
    const val APP_ROLE = "finaxis_app"

    /** The login role the application's pool connects as: a member of [APP_ROLE], nothing more. */
    const val APP_LOGIN_ROLE = "finaxis_app_login"

    private const val APP_LOGIN_PASSWORD = "finaxis_app_login"

    /**
     * A test-only NOLOGIN role holding one thing, `SET` on `session_replication_role`, which
     * [APP_LOGIN_ROLE] may `SET ROLE` to but does not inherit (`INHERIT FALSE`). It lets the one
     * suite that must bypass a foreign key inside the application's own posting transaction do so
     * explicitly, for a single statement. What the login role **inherits** stays production's, but
     * the role is not "exactly production's": through `SET ROLE` it can reach what production's
     * login role cannot, disabling triggers and foreign keys for a session, so a test that
     * proves a trigger or a key refuses the application must not `SET ROLE` first.
     * `ApplicationRolePrivilegesTests` pins the login role's memberships to exactly [APP_ROLE]
     * and this role, with this one non-inheriting. No deployment has it.
     */
    const val REPLICA_SWITCH_ROLE = "finaxis_test_replica_switch"

    private val databaseSequence = AtomicInteger()

    private val postgres: PostgreSQLContainer by lazy {
        PostgreSQLContainer(DockerImageName.parse(TestContainerImages.POSTGRES))
            .withCommand("postgres", "-c", "fsync=off", "-c", "max_connections=$MAX_CONNECTIONS")
            .apply {
                start()
                admin { c ->
                    c.createStatement().use { s ->
                        s.execute("CREATE ROLE $APP_ROLE NOLOGIN")
                        s.execute(
                            "CREATE ROLE $APP_LOGIN_ROLE LOGIN PASSWORD '$APP_LOGIN_PASSWORD' " +
                                "IN ROLE $APP_ROLE",
                        )
                        s.execute("CREATE ROLE $REPLICA_SWITCH_ROLE NOLOGIN")
                        s.execute(
                            "GRANT SET ON PARAMETER session_replication_role " +
                                "TO $REPLICA_SWITCH_ROLE",
                        )
                        s.execute(
                            "GRANT $REPLICA_SWITCH_ROLE TO $APP_LOGIN_ROLE " +
                                "WITH INHERIT FALSE, SET TRUE",
                        )
                    }
                }
            }
    }

    /** The credentials and bucket of [seaweedfs], the defaults of `application.yaml`. */
    const val S3_ACCESS_KEY = "finaxis"
    const val S3_SECRET_KEY = "finaxis-local-secret"
    const val S3_BUCKET = "finaxis-documents"

    private const val S3_PORT = 8333

    /**
     * The S3-compatible store of the document tests, started on first use: only the contexts that
     * import [DocumentStorageTestConfiguration] reach it.
     */
    val seaweedfs: GenericContainer<*> by lazy {
        GenericContainer(DockerImageName.parse(TestContainerImages.SEAWEEDFS))
            .withEnv("AWS_ACCESS_KEY_ID", S3_ACCESS_KEY)
            .withEnv("AWS_SECRET_ACCESS_KEY", S3_SECRET_KEY)
            .withEnv("S3_BUCKET", S3_BUCKET)
            .withExposedPorts(S3_PORT)
            .waitingFor(Wait.forHttp("/healthz").forPort(S3_PORT))
            .withStartupTimeout(Duration.ofMinutes(2))
            .apply { start() }
    }

    /** The S3 endpoint of [seaweedfs]. */
    val s3Endpoint: String get() = "http://${seaweedfs.host}:${seaweedfs.getMappedPort(S3_PORT)}"

    /**
     * The observability stack - an OpenTelemetry collector, Grafana, Loki, Tempo, Prometheus and
     * Pyroscope in one image - is the heaviest container in the suite, and on a loaded CI runner
     * it can take longer than Testcontainers' default 60-second startup wait to log that it is up.
     * That wait is a ceiling, not a delay: a fast start is still fast.
     */
    val lgtm: LgtmStackContainer by lazy {
        SharedLgtmStackContainer(DockerImageName.parse(TestContainerImages.GRAFANA_OTEL_LGTM))
            .withStartupTimeout(Duration.ofMinutes(3))
            .apply { start() }
    }

    /** Creates an empty database on the shared server, for one Spring context. */
    fun newDatabase(): IsolatedPostgresDatabase {
        val name = "context_${databaseSequence.incrementAndGet()}"
        postgres.admin { it.createStatement().use { s -> s.execute("CREATE DATABASE $name") } }
        return IsolatedPostgresDatabase(name)
    }

    /**
     * Runs [statements] as the server's superuser on its default database: the roles and databases
     * a migration probe sets up and drops, which no context's own connection may create.
     */
    fun executeAsSuperuser(vararg statements: String) =
        postgres.admin { c -> c.createStatement().use { s -> statements.forEach(s::execute) } }

    /** The JDBC URL of [database] on the shared server. */
    fun jdbcUrl(database: String): String =
        postgres.jdbcUrl.replaceFirst("/${postgres.databaseName}?", "/$database?")

    /** The superuser's name and password, for a probe that migrates a database of its own. */
    val superuser: Pair<String, String> get() = postgres.username to postgres.password

    /**
     * An outbox poller that dispatches promptly, for a context whose tests wait for the work an
     * event causes. The test `application.yaml` keeps it still for every other context.
     *
     * Production polls every 2s; a dozen integration classes share a context and a database here,
     * so a faster poll drains their queued records without weakening an assertion.
     */
    fun outboxPollingProperties(): DynamicPropertyRegistrar =
        DynamicPropertyRegistrar { registry ->
            registry.add("namastack.outbox.polling.fixed.interval") { "200ms" }
        }

    private fun PostgreSQLContainer.admin(block: (Connection) -> Unit) =
        DriverManager.getConnection(jdbcUrl, username, password).use(block)

    /**
     * One context's database on the shared server, pointed at by what Spring Boot's own service
     * connection offered for a container of its own, split by role: JDBC for the application's
     * pool connects as [APP_LOGIN_ROLE], and Flyway's separate connection ([owner], registered as
     * its own bean by each test configuration) as the superuser that owns the schema. Dropped
     * when its context closes, so evicted contexts do not accumulate on the server.
     */
    class IsolatedPostgresDatabase internal constructor(
        private val name: String,
    ) : JdbcConnectionDetails,
        AutoCloseable {
        /** The server's own JDBC URL (parameters included), naming this database instead. */
        private val url: String =
            postgres.jdbcUrl.replaceFirst("/${postgres.databaseName}?", "/$name?").also {
                check(it != postgres.jdbcUrl) { "Unexpected JDBC URL shape: ${postgres.jdbcUrl}" }
            }

        override fun getUsername(): String = APP_LOGIN_ROLE

        override fun getPassword(): String = APP_LOGIN_PASSWORD

        override fun getJdbcUrl(): String = url

        override fun getDriverClassName(): String = postgres.driverClassName

        /** Flyway's connection: the superuser, who creates and so owns every table. */
        val owner: FlywayConnectionDetails =
            object : FlywayConnectionDetails {
                override fun getUsername(): String = postgres.username

                override fun getPassword(): String = postgres.password

                override fun getJdbcUrl(): String = url

                override fun getDriverClassName(): String = postgres.driverClassName
            }

        /**
         * jOOQ over a connection as the owner (a superuser), for the fixtures the application
         * role is refused by design: rewriting or deleting a journal row, DDL, and
         * `session_replication_role`. A connection per statement, or one per `transaction { }`;
         * it sees only what the application has committed.
         */
        val ownerDsl: DSLContext by lazy {
            // With Spring Boot's exception translation, as the application's DSLContext has, so a
            // constraint refusal on either connection is the same DataIntegrityViolationException.
            DSL.using(
                DefaultConfiguration()
                    .set(ownerDataSource)
                    .set(SQLDialect.POSTGRES)
                    .set(ExceptionTranslatorExecuteListener.DEFAULT),
            )
        }

        /** A connection per call as the owner (a superuser), for what [ownerDsl] is for. */
        val ownerDataSource: DataSource by lazy {
            DriverManagerDataSource(url, postgres.username, postgres.password)
        }

        /**
         * A [JdbcTemplate] on [ownerDataSource] that joins [ownerTransactionManager]'s
         * transactions: for the migration tests, which re-run a migration's SQL as the role Flyway
         * runs it as, and roll their crafted rows back.
         */
        val ownerJdbcTemplate: JdbcTemplate by lazy { JdbcTemplate(ownerDataSource) }

        /** Transactions on [ownerDataSource], for [ownerJdbcTemplate]. */
        val ownerTransactionManager: PlatformTransactionManager by lazy {
            DataSourceTransactionManager(ownerDataSource)
        }

        override fun close() {
            ignoringFailure {
                postgres.admin { c ->
                    c.createStatement().use {
                        it.execute(
                            "DROP DATABASE IF EXISTS $name WITH (FORCE)",
                        )
                    }
                }
            }
        }
    }

    /**
     * Spring Boot closes every container bean with its context, which would stop the one LGTM
     * stack every other context is still connected to. This one is never stopped by a context;
     * Ryuk removes it when the JVM exits.
     */
    private class SharedLgtmStackContainer(
        image: DockerImageName,
    ) : LgtmStackContainer(image) {
        override fun stop() = Unit
    }
}

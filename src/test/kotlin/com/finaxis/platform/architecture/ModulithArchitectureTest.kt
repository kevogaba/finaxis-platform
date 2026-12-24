package com.finaxis.platform.architecture

import com.finaxis.platform.PlatformApplication
import com.finaxis.platform.regulatory.domain.RegulatoryPack
import com.finaxis.platform.regulatory.domain.RegulatoryPackVersionStatus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.modulith.core.ApplicationModules
import org.springframework.modulith.docs.Documenter
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Spring Modulith verification for the application module graph discovered from the main
 * application package.
 */
class ModulithArchitectureTest {
    @Test
    fun `verifies Spring Modulith module boundaries`() {
        ApplicationModules.of(PlatformApplication::class.java).verify()
    }

    @Test
    fun `the regulatory module is declared and owns its domain types`() {
        val module =
            ApplicationModules
                .of(PlatformApplication::class.java)
                .getModuleByName("regulatory")
                .orElseThrow()

        assertEquals("Regulatory", module.displayName)
        assertTrue(module.contains(RegulatoryPackVersionStatus::class.java))
        assertTrue(module.contains(RegulatoryPack::class.java))
    }

    /**
     * Runs in a JVM of its own, because writing the documentation compares classes millions of
     * times and Mockito's inline mock maker, once any test of this JVM has mocked a class, puts a
     * map lookup into every `Object.equals`. Here it took 187 to 308 s; in a fresh JVM, about 20.
     */
    @Test
    fun `writes Spring Modulith documentation`(
        @TempDir dir: File,
    ) {
        val outputDir = File("build/spring-modulith-docs")
        outputDir.deleteRecursively()

        // The class path goes through an argument file: it is too long for a command line.
        val arguments = dir.resolve("arguments")
        val classPath = System.getProperty("java.class.path").replace("\\", "\\\\")
        arguments.writeText(
            listOf("-Xmx1g", "-cp", "\"$classPath\"", ModulithDocumentation::class.java.name)
                .joinToString("\n"),
        )
        val log = dir.resolve("log")
        val process =
            ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").path,
                "@${arguments.path}",
            ).redirectErrorStream(true)
                .redirectOutput(log)
                .start()
        try {
            assertTrue(process.waitFor(DOCUMENTATION_MINUTES, TimeUnit.MINUTES), "still running")
        } finally {
            process.destroyForcibly()
        }
        assertEquals(0, process.exitValue(), log.readText())

        assertTrue(outputDir.isDirectory, "Documenter should create $outputDir")
        val written = outputDir.listFiles()?.map { it.name }.orEmpty()
        assertTrue("components.puml" in written, "expected an overall components diagram")
        assertTrue("all-docs.adoc" in written, "expected a combined documentation file")
        assertTrue(
            written.any { it.startsWith("module-") && it.endsWith(".adoc") },
            "expected at least one per-module documentation file",
        )
    }

    private companion object {
        const val DOCUMENTATION_MINUTES = 5L
    }
}

/** Writes the module documentation to `build/spring-modulith-docs`; the test above starts it. */
object ModulithDocumentation {
    @JvmStatic
    fun main(args: Array<String>) {
        Documenter(ApplicationModules.of(PlatformApplication::class.java)).writeDocumentation()
    }
}

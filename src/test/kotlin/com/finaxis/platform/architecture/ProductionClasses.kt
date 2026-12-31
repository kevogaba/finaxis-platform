package com.finaxis.platform.architecture

import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.core.importer.Location
import org.springframework.core.io.support.PathMatchingResourcePatternResolver
import java.lang.ref.SoftReference
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.toPath

/**
 * The application's production bytecode (`com.finaxis.platform`, test classes excluded), imported
 * once per test JVM and shared by every ArchUnit rule class.
 *
 * Each rule class used to import it in a property initializer, and JUnit makes a new instance of
 * the class for every test method, so a run re-read the whole codebase's class files once per
 * rule - about seventy times, a few seconds each. [JavaClasses] is an immutable snapshot, and every
 * one of those imports asked for exactly this set, so one import answers them all.
 *
 * A rule that needs a different set (the deliberately non-compliant fixtures under `fixtures`)
 * imports it itself.
 *
 * It is held softly: the model takes hundreds of megabytes, and once the rule classes have run, the
 * rest of the JVM's tests need that heap for their Spring contexts. For the same reason a test
 * outside this package, which runs when those contexts already fill the heap, asks [names] or
 * [mentioning], which read the class files and build no model of the whole codebase.
 */
internal object ProductionClasses {
    private var imported = SoftReference<JavaClasses>(null)

    val all: JavaClasses
        @Synchronized get() =
            imported.get() ?: ClassFileImporter()
                .withImportOption(ImportOption.DoNotIncludeTests())
                .importPackages("com.finaxis.platform")
                .also { imported = SoftReference(it) }

    /** The name of every class in [all], read from the class files' paths alone. */
    val names: Set<String> by lazy { files.keys }

    /** The classes of [all] whose class file names [type], and no other: a model of a few. */
    fun mentioning(type: Class<*>): JavaClasses {
        val internalName = type.name.replace('.', '/')
        return ClassFileImporter().importPaths(
            files.values.filter { internalName in Files.readString(it, Charsets.ISO_8859_1) },
        )
    }

    private val files: Map<String, Path> by lazy {
        PathMatchingResourcePatternResolver()
            .getResources("classpath*:$ROOT/**/*.class")
            .map { it.uri }
            .filter { ImportOption.DoNotIncludeTests().includes(Location.of(it)) }
            .map { it.toPath() }
            .associateBy { nameOf(it) }
    }

    private fun nameOf(file: Path): String =
        (ROOT + file.invariantSeparatorsPathString.substringAfterLast("/$ROOT"))
            .removeSuffix(".class")
            .replace('/', '.')

    private const val ROOT = "com/finaxis/platform"
}

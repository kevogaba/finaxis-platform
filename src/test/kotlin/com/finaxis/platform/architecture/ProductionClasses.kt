package com.finaxis.platform.architecture

import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import java.lang.ref.SoftReference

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
 * rest of the JVM's tests need that heap for their Spring contexts.
 */
internal object ProductionClasses {
    private var imported = SoftReference<JavaClasses>(null)

    val all: JavaClasses
        @Synchronized get() =
            imported.get() ?: ClassFileImporter()
                .withImportOption(ImportOption.DoNotIncludeTests())
                .importPackages("com.finaxis.platform")
                .also { imported = SoftReference(it) }
}

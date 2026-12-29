package com.streamhub.tv.shell

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * A crash report is text sent to the server and read there as it is. The release build is shrunk by
 * R8; if R8 also renamed classes, a report would read "at a3.b.o(SourceFile:12)" and nobody could
 * say where the app failed. These rules must stay in the release build's rule file.
 */
class ReadableCrashReportsTest {
    private val rules = sequenceOf("proguard-rules.pro", "app/proguard-rules.pro").map(::File).first { it.isFile }
        .readLines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }

    @Test fun theReleaseBuildKeepsClassAndMethodNames() {
        assertTrue("-dontobfuscate is missing from proguard-rules.pro", "-dontobfuscate" in rules)
    }

    @Test fun theReleaseBuildKeepsFileNamesAndLineNumbers() {
        val kept = rules.filter { it.startsWith("-keepattributes") }.flatMap { it.removePrefix("-keepattributes").split(',').map(String::trim) }
        assertTrue("SourceFile" in kept)
        assertTrue("LineNumberTable" in kept)
    }

    @Test fun theAppsOwnExceptionClassesKeepTheirOwnNames() {
        // R8 folds small classes into one another; a report would then name another exception.
        assertTrue(rules.any { it.startsWith("-keep") && it.endsWith("class com.streamhub.tv.** extends java.lang.Throwable") })
    }
}

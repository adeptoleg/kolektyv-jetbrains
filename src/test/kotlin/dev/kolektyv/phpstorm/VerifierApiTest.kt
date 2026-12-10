package dev.kolektyv.phpstorm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.File
import java.net.URI
import java.util.jar.JarFile
import org.junit.Test

/** Marketplace verifier: the plugin must not touch deprecated / experimental API of the platform it does not use. */
class VerifierApiTest {
    @Test
    fun toolWindowFactoryDeclaresOnlyWhatItImplements() {
        // Kotlin compatibility bridges would declare every default method of ToolWindowFactory here
        // (isApplicable, isDoNotActivateOnStart, getAnchor, getIcon, manage…) — the verifier counts them as usages.
        val declared = CollectiveToolWindowFactory::class.java.declaredMethods.filter { !it.isSynthetic }.map { it.name }.toSet()
        assertEquals(setOf("createToolWindowContent"), declared)
    }

    @Test
    fun noClassUsesApiScheduledForRemoval() {
        // Both SimpleListCellRenderer.create overloads are scheduled for removal (verifier of 0.5.14, IDE 263);
        // the platform's replacement is textListCellRenderer / listCellRenderer of the UI DSL.
        val url = CollectiveToolWindowFactory::class.java.getResource("CollectiveToolWindowFactory.class")!!
        val classes: Map<String, ByteArray> = when (url.protocol) {   // tests run over the plugin jar or over class dirs
            "jar" -> JarFile(File(URI(url.path.substringBefore("!/")))).use { jar ->
                jar.entries().toList().filter { it.name.startsWith("dev/kolektyv/") && it.name.endsWith(".class") }
                    .associate { it.name to jar.getInputStream(it).readBytes() }
            }
            else -> File(url.toURI()).parentFile.walkTopDown().filter { it.extension == "class" }.associate { it.name to it.readBytes() }
        }
        assertTrue("no compiled classes at $url", classes.size > 5)
        val users = classes.filter { (_, bytes) -> String(bytes, Charsets.ISO_8859_1).contains("com/intellij/ui/SimpleListCellRenderer") }.keys
        assertEquals(emptySet<String>(), users)
    }
}

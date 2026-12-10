package dev.kolektyv.phpstorm

import org.junit.Assert.assertEquals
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
}

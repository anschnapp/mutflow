package io.github.anschnapp.mutflow.gradle

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KotlinVersionCheckTest {

    private fun check(used: String) = KotlinVersionCheck.mismatchMessage(
        used = used,
        mutflowVersion = "1.8.0",
        required = "2.5",
        previousLine = "2.4",
        previousLineLastMutflow = "1.7.1",
    )

    @Test
    fun `same line passes, including patch and pre-release versions`() {
        assertNull(check("2.5.0"))
        assertNull(check("2.5.21"))
        assertNull(check("2.5.20-RC"))
    }

    @Test
    fun `previous line names the last mutflow release for it`() {
        val message = assertNotNull(check("2.4.21"))
        assertTrue("mutflow 1.8.0 requires Kotlin 2.5.x" in message, message)
        assertTrue("Upgrade Kotlin to 2.5.x" in message, message)
        assertTrue("stay on mutflow 1.7.1, the last release for Kotlin 2.4.x" in message, message)
    }

    @Test
    fun `older line points to the README table`() {
        val message = assertNotNull(check("2.3.0"))
        assertTrue("Upgrade Kotlin to 2.5.x" in message, message)
        assertTrue("README" in message, message)
    }

    @Test
    fun `newer line points to a matching mutflow release`() {
        val message = assertNotNull(check("2.6.0"))
        assertTrue("mutflow release built for Kotlin 2.6" in message, message)
        assertNotNull(check("3.0.0"))
    }

    @Test
    fun `two digit minor compares numerically, not as text`() {
        val message = assertNotNull(check("2.10.0"))
        assertTrue("mutflow release built for" in message, message)
    }
}

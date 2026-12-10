package org.schabi.newpipe.drivedeck

import org.junit.Assert.assertEquals
import org.junit.Test

class YoutubeIdentityResetTest {
    private class Recorder(private val failing: Set<String> = emptySet()) : YoutubeIdentityReset.Hooks {
        val calls = mutableListOf<String>()

        private fun step(name: String) {
            calls.add(name)
            if (name in failing) throw IllegalStateException("$name failed")
        }

        override fun clearCaptchaCookie() = step("captcha")
        override fun dropResolvedStreams() = step("streams")
        override fun restartAttestation() = step("attestation")
    }

    @Test fun everythingTiedToTheOldAddressIsForgotten() {
        val recorder = Recorder()
        YoutubeIdentityReset.reset(recorder)
        assertEquals(listOf("captcha", "streams", "attestation"), recorder.calls)
    }

    @Test fun aFailingStepDoesNotStopTheOthers() {
        for (failing in listOf("captcha", "streams", "attestation")) {
            val recorder = Recorder(setOf(failing))
            val heard = mutableListOf<Exception>()
            YoutubeIdentityReset.reset(recorder, heard::add)
            assertEquals(1, heard.size)
            assertEquals("after $failing failed", listOf("captcha", "streams", "attestation"), recorder.calls)
        }
    }

    @Test fun theResetHasNoStepThatCouldSignTheUserOut() {
        // The hooks are the whole surface: none of them can touch the YouTube sign-in
        // (cookies or PO token), subscriptions, history or settings.
        val names = YoutubeIdentityReset.Hooks::class.java.declaredMethods.map { it.name }.sorted()
        assertEquals(listOf("clearCaptchaCookie", "dropResolvedStreams", "restartAttestation"), names)
    }
}

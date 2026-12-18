package org.schabi.newpipe.error

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.schabi.newpipe.extractor.exceptions.AntiBotException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException

/** DD: which errors offer a Proton server switch on the error panel (upstream v5.7.0 merge). */
class ErrorResolverProtonTest {
    private companion object {
        const val YOUTUBE = 0
    }

    @Test fun theBotCheckOffersASwitch() {
        assertTrue(ErrorResolver.resolve(AntiBotException("Sign in to confirm you’re not a bot")).protonBlock)
    }

    @Test fun theBotCheckMessageDeepInTheCausesOffersASwitch() {
        val wrapped = RuntimeException("load failed", IllegalStateException("Sign in to confirm you're not a bot"))
        assertTrue(ErrorResolver.resolve(wrapped).protonBlock)
    }

    @Test fun aCaptchaKeepsItsOwnRecoveryAndOffersNoSwitch() {
        // With the service known, so naming it needs no lookup of every service's site.
        val captcha = ReCaptchaException(YOUTUBE, "captcha", "https://www.youtube.com/sorry/index")
        assertFalse(ErrorResolver.resolve(captcha).protonBlock)
        assertFalse(ErrorResolver.resolve(RuntimeException("wrapped", captcha)).protonBlock)
    }

    @Test fun otherFailuresOfferNoSwitch() {
        assertFalse(ErrorResolver.resolve(ContentNotAvailableException("gone")).protonBlock)
        assertFalse(ErrorResolver.resolve(RuntimeException("boom")).protonBlock)
    }
}

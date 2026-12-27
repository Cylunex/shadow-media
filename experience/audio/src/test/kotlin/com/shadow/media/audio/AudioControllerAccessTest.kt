package com.shadow.media.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioControllerAccessTest {
    @Test fun localControllersMustMatchBothUidAndPackage() {
        assertTrue(acceptsAudioController(42, 42, "app", "app", false))
        assertFalse(acceptsAudioController(43, 42, "app", "app", false))
        assertFalse(acceptsAudioController(42, 42, "other", "app", false))
        assertTrue(acceptsAudioController(43, 42, "car", "app", true))
    }
}

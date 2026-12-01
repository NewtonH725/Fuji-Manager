package com.fujimanager

import org.junit.Assert.assertEquals
import org.junit.Test

class BootstrapSanityTest {
    @Test
    fun packageNamespaceIsValid() {
        assertEquals("com.fujimanager", BuildConfig.APPLICATION_ID)
    }
}

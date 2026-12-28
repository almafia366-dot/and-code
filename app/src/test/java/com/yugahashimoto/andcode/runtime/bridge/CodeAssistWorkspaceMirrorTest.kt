package com.yugahashimoto.andcode.runtime.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeAssistWorkspaceMirrorTest {
    @Test
    fun projectMirrorPathIsStableAndScopedToTheBridgeDirectory() {
        val project = "/storage/emulated/0/Android/data/com.tyron.code/files/codeassist/projects/demo"
        val first = codeAssistMirrorPath(project)

        assertEquals(first, codeAssistMirrorPath(project))
        assertTrue(first.startsWith("/workspace/.andcode/bridge/"))
        assertNotEquals(first, codeAssistMirrorPath("${project}-other"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun blankProjectPathIsRejected() {
        codeAssistMirrorPath(" ")
    }

    @Test
    fun bridgeAuthenticationRequiresThePinnedCodeAssistPackageAndCertificate() {
        val releaseCertificate = "bcd2872af7a0c8e886ef12a8a15ccb3177b447ddf9cf4c7023fee771a5358721"
        val stableDebugCertificate = "dd2928cff368e4ff2d61368095bb5cf3174449fdb20df67d5196d12edf1731de"

        assertTrue(isTrustedCodeAssistCaller(setOf("com.tyron.code"), setOf(releaseCertificate)))
        assertTrue(isTrustedCodeAssistCaller(setOf("com.tyron.code"), setOf(stableDebugCertificate)))
        assertFalse(isTrustedCodeAssistCaller(setOf("com.example.impostor"), setOf(certificate)))
        assertFalse(isTrustedCodeAssistCaller(setOf("com.tyron.code"), setOf("00".repeat(32))))
    }
}

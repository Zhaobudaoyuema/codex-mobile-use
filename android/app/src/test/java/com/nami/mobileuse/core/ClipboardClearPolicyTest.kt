package com.nami.mobileuse.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardClearPolicyTest {
    @Test fun clearsWhenMetadataIsHiddenOrMatches() {
        assertTrue(shouldClearTemporaryClipboard("nami-1", null))
        assertTrue(shouldClearTemporaryClipboard("nami-1", "nami-1"))
    }

    @Test fun preservesClearlyReplacedOrUnownedClipboard() {
        assertFalse(shouldClearTemporaryClipboard("nami-1", "other"))
        assertFalse(shouldClearTemporaryClipboard(null, null))
    }
}

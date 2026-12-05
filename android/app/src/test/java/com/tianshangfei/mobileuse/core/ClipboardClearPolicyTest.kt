package com.tianshangfei.mobileuse.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardClearPolicyTest {
    @Test fun clearsWhenMetadataIsHiddenOrMatches() {
        assertTrue(shouldClearTemporaryClipboard("tianshangfei-1", null))
        assertTrue(shouldClearTemporaryClipboard("tianshangfei-1", "tianshangfei-1"))
    }

    @Test fun preservesClearlyReplacedOrUnownedClipboard() {
        assertFalse(shouldClearTemporaryClipboard("tianshangfei-1", "other"))
        assertFalse(shouldClearTemporaryClipboard(null, null))
    }
}

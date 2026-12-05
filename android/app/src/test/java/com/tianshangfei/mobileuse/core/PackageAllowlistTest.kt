package com.tianshangfei.mobileuse.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PackageAllowlistTest {

    @Test
    fun emptyAllowlistAllowsEveryNonEmptyPackage() {
        val allowlist = PackageAllowlist()
        assertTrue(allowlist.isAllowed("com.android.settings"))
        assertTrue(allowlist.isAllowed("com.tencent.mm"))
        assertFalse(allowlist.isAllowed(""))
        assertTrue(allowlist.allowsAll())
        assertTrue(allowlist.allowedPackages().isEmpty())
    }

    @Test
    fun parseCommaSeparated() {
        val allowlist = PackageAllowlist.parse("com.android.settings, com.tencent.mm")
        assertTrue(allowlist.isAllowed("com.android.settings"))
        assertTrue(allowlist.isAllowed("com.tencent.mm"))
        assertFalse(allowlist.isAllowed("com.other"))
        assertFalse(allowlist.allowsAll())
    }

    @Test
    fun parseBlankIsEmpty() {
        assertTrue(PackageAllowlist.parse("").allowedPackages().isEmpty())
        assertTrue(PackageAllowlist.parse(null).allowedPackages().isEmpty())
    }

    @Test
    fun exactMatchOnly() {
        val allowlist = PackageAllowlist.parse("com.foo.bar")
        assertTrue(allowlist.isAllowed("com.foo.bar"))
        assertFalse(allowlist.isAllowed("com.foo.bar.baz"))
    }
}

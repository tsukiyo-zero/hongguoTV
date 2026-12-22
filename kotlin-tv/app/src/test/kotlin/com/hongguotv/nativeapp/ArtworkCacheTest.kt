// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArtworkCacheTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun keepsLegacyKeysAndEvictsOldest() {
        val dir = folder.newFolder()
        val cache = ArtworkCache(dir)
        val bytes = byteArrayOf(1, 2, 3)
        val url = "https://example.test/封面"
        val name = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val old = dir.resolve(name)
        old.writeBytes(bytes)
        old.setLastModified(System.currentTimeMillis() - 60000)
        assertArrayEquals(bytes, cache.get(url))
        repeat(100) { cache.put(it.toString(), bytes) }
        assertEquals(100, dir.listFiles()!!.size)
        assertNull(cache.get(url))
        assertArrayEquals(bytes, cache.get("99"))
    }
}

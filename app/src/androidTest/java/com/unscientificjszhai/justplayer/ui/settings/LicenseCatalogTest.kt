package com.unscientificjszhai.justplayer.ui.settings

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证随应用分发的离线许可清单具备有效归属、许可正文和构件版本。 */
class LicenseCatalogTest {
    /** 读取 APK 中的许可清单，逐项检查归属与许可正文非空、构件坐标含版本且唯一，并确认 SMBJ 和 LibVLC 都在清单中。 */
    @Test fun everyDistributedComponentResolvesToNonemptyOfflineTermsAndVersion() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val catalog =
            context.assets
                .open("open_source_licenses.json")
                .bufferedReader()
                .use { JSONObject(it.readText()) }
        val terms = catalog.getJSONObject("licenses")
        val all = catalog.getJSONArray("components")
        val coordinates = mutableSetOf<String>()
        for (i in 0 until all.length()) {
            val group = all.getJSONObject(i)
            assertTrue(group.getString("attribution").isNotBlank())
            val ids = group.getJSONArray("licenses")
            assertTrue(ids.length() > 0)
            for (j in 0 until ids.length()) assertTrue(terms.getString(ids.getString(j)).isNotBlank())
            val artifacts = group.getJSONArray("artifacts")
            for (j in 0 until artifacts.length()) {
                val artifact = artifacts.getString(j)
                assertTrue("重复的构件 $artifact", coordinates.add(artifact))
                assertTrue(artifact.substringAfterLast(':').any(Char::isDigit))
            }
        }
        assertTrue(coordinates.any { it.startsWith("com.hierynomus:smbj:") })
        assertTrue(coordinates.any { it.startsWith("org.videolan.android:libvlc-all:") })
    }
}

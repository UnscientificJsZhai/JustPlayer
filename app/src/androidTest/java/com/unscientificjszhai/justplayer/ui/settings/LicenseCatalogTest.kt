package com.unscientificjszhai.justplayer.ui.settings

import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test

/** 验证随应用分发的离线许可清单可用。 */
class LicenseCatalogTest {
    /** 读取 APK 中的许可清单，确认每个可展开的组件有唯一名称、可解析的许可正文及非空的随附声明。 */
    @Test fun eachComponentHasAUniqueNameAndResolvesToOfflineTerms() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val catalog =
            context.assets
                .open("open_source_licenses.json")
                .bufferedReader()
                .use { JSONObject(it.readText()) }
        val terms = catalog.getJSONObject("licenses")
        val all = catalog.getJSONArray("components")
        val names = mutableSetOf<String>()
        for (i in 0 until all.length()) {
            val group = all.getJSONObject(i)
            val name = group.getString("name")
            assertTrue(name.isNotBlank())
            assertTrue("重复的组件 $name", names.add(name))
            val ids = group.getJSONArray("licenses")
            assertTrue(ids.length() > 0)
            for (j in 0 until ids.length()) assertTrue(terms.getString(ids.getString(j)).isNotBlank())
            group.optJSONArray("notices")?.let { notices ->
                for (j in 0 until notices.length()) assertTrue(notices.getString(j).isNotBlank())
            }
        }
        val licenseKeys = terms.keys().asSequence().toSet()
        assertTrue(
            "不应包含任何 GPL 或 LGPLv3 许可证：$licenseKeys",
            licenseKeys.none { it.startsWith("GPL") || it.contains("LGPL-3") || it.contains("LGPLv3") },
        )
        assertTrue("SMBJ" in names && "FFmpeg" in names && "AndroidX · media3" in names)
    }
}

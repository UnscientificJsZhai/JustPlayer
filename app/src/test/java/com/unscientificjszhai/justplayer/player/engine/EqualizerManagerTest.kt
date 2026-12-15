package com.unscientificjszhai.justplayer.player.engine

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.unscientificjszhai.justplayer.domain.model.EqualizerCurve
import com.unscientificjszhai.justplayer.domain.model.EqualizerPreset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 验证自定义均衡曲线按预设名称持久保存，并校验频段与增益参数。 */
class EqualizerManagerTest {
    @get:Rule
    val temp = TemporaryFolder()

    /** 写入两个预设后用带首尾空格的名称更新其中一个，重开存储核对曲线，并验证错误频段数量与非法前级增益均被拒绝。 */
    @Test
    fun customCurveUpdatesOnlyNamedPreset_andIsReadAfterReopeningPreferences() =
        runTest {
            val file = File(temp.root, "eq.preferences_pb")

            fun manager(scope: CoroutineScope) = EqualizerManager(PreferenceDataStoreFactory.create(scope = scope) { file })
            val job = SupervisorJob()
            val writer = manager(CoroutineScope(job + Dispatchers.IO))
            val headphones = EqualizerCurve(3f, List(10) { it * 0.5f })
            val speakers = EqualizerCurve(-2f, List(10) { -it.toFloat() })
            val updated = EqualizerCurve(1f, List(10) { 4f - it })
            try {
                writer.saveCustom("耳机", headphones)
                writer.saveCustom("音箱", speakers)
                writer.saveCustom(" 耳机 ", updated)
            } finally {
                job.cancelAndJoin()
            }
            assertEquals(
                listOf(EqualizerPreset("耳机", updated), EqualizerPreset("音箱", speakers)),
                manager(backgroundScope).customPresets.first(),
            )
            assertThrows(IllegalArgumentException::class.java) { EqualizerCurve(bands = listOf(1f)) }
            assertThrows(IllegalArgumentException::class.java) { EqualizerCurve(preAmp = Float.NaN) }
        }

    /** 删除带空白的名称对应的自定义预设后核对剩余列表，并向存储写入损坏 JSON 验证平滑回退为空列表。 */
    @Test
    fun deleteCustom_removesTargetPresetAndCorruptedJsonFallsBackToEmptyList() =
        runTest {
            val file = File(temp.root, "delete-eq.preferences_pb")
            val key = stringPreferencesKey("custom_equalizer_presets")
            val store = PreferenceDataStoreFactory.create(scope = backgroundScope) { file }
            val manager = EqualizerManager(store)
            val curveA = EqualizerCurve(2f, List(10) { 1f })
            val curveB = EqualizerCurve(-1f, List(10) { -1f })

            manager.saveCustom("耳机", curveA)
            manager.saveCustom("音箱", curveB)
            manager.deleteCustom(" 耳机 ")
            assertEquals(listOf(EqualizerPreset("音箱", curveB)), manager.customPresets.first())

            store.edit { it[key] = "not-json[" }
            assertEquals(emptyList<EqualizerPreset>(), manager.customPresets.first())
        }
}

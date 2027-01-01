package com.unscientificjszhai.justplayer.player.plugin

import android.os.Parcel
import android.os.SharedMemory
import android.system.ErrnoException
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 单组件插桩单元测试：验证 Android [SharedMemory] 在剥夺写权限（`PROT_READ`）后对本进程与经
 * [Parcel] 反序列化传递后的接收端均强制拦截可写映射，并验证多档位视频帧尺寸缓冲的创建与回收。
 */
@RunWith(AndroidJUnit4::class)
class SharedMemoryProtectionTest {
    /**
     * 测试场景：宿主写入编码输入包后对 [SharedMemory] 调用 `setProtect(PROT_READ)` 降权。
     * 触发操作：先可写映射填入确定性载荷并降权为只读，随后分别尝试 `mapReadOnly()` 与 `mapReadWrite()`。
     * 预期结果：只读映射可完整读出原字节内容，尝试可写映射立即抛出 `ErrnoException`（`EPERM` 或 `EACCES`）。
     */
    @Test
    fun setProtectReadOnly_blocksReadWriteMappingWhilePreservingPayload() {
        val payload = ByteArray(TEST_INPUT_BYTES) { index -> ((index * 31 + 7) and BYTE_MASK).toByte() }
        val memory = SharedMemory.create("jp_p0_input_ro", payload.size)
        try {
            val writable = memory.mapReadWrite()
            try {
                writable.put(payload)
            } finally {
                SharedMemory.unmap(writable)
            }

            memory.setProtect(OsConstants.PROT_READ)

            val readOnly = memory.mapReadOnly()
            try {
                val actual = ByteArray(payload.size)
                readOnly.get(actual)
                assertArrayEquals("只读映射读出内容必须与写入一致", payload, actual)
            } finally {
                SharedMemory.unmap(readOnly)
            }

            try {
                val illegal = memory.mapReadWrite()
                SharedMemory.unmap(illegal)
                fail("剥夺写权限后的 SharedMemory 不得允许 mapReadWrite")
            } catch (expected: ErrnoException) {
                assertTrue(
                    "预期内核返回 EPERM 或 EACCES，实际 errno=${expected.errno}",
                    expected.errno == OsConstants.EPERM || expected.errno == OsConstants.EACCES,
                )
            }
        } finally {
            memory.close()
        }
    }

    /**
     * 测试场景：模拟宿主将已降权为 `PROT_READ` 的输入 [SharedMemory] 通过 Binder [Parcel] 传递至隔离插件侧。
     * 触发操作：对只读 [SharedMemory] 执行 `writeToParcel` / `CREATOR.createFromParcel` 后，在反序列化副本上尝试读取与可写映射。
     * 预期结果：反序列化得到的句柄仍保持 `PROT_READ` 限制，可正常 `mapReadOnly()` 读取字节，调用 `mapReadWrite()` 必然抛出 `ErrnoException`。
     */
    @Test
    fun parcelRoundTrip_preservesReadOnlyProtectionOnDeserializedHandle() {
        val payload = "JustPlayer-Phase0-SharedMemory-RO-Guard".toByteArray(Charsets.UTF_8)
        val source = SharedMemory.create("jp_p0_parcel_ro", payload.size)
        val parcel = Parcel.obtain()
        var received: SharedMemory? = null
        try {
            val writable = source.mapReadWrite()
            try {
                writable.put(payload)
            } finally {
                SharedMemory.unmap(writable)
            }
            source.setProtect(OsConstants.PROT_READ)

            source.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            received = SharedMemory.CREATOR.createFromParcel(parcel)
            assertNotNull("Parcel 反序列化应返回有效 SharedMemory 句柄", received)
            val peerHandle = checkNotNull(received)

            val readOnly = peerHandle.mapReadOnly()
            try {
                val actual = ByteArray(payload.size)
                readOnly.get(actual)
                assertArrayEquals(payload, actual)
            } finally {
                SharedMemory.unmap(readOnly)
            }

            try {
                val illegal = peerHandle.mapReadWrite()
                SharedMemory.unmap(illegal)
                fail("经 Parcel 传递的只读 SharedMemory 必须持续拒绝 mapReadWrite")
            } catch (expected: ErrnoException) {
                assertTrue(
                    "预期内核返回 EPERM 或 EACCES，实际 errno=${expected.errno}",
                    expected.errno == OsConstants.EPERM || expected.errno == OsConstants.EACCES,
                )
            }
        } finally {
            received?.close()
            source.close()
            parcel.recycle()
        }
    }

    /**
     * 测试场景：验证 PCM、1080p 8-bit YUV420P 与 4K 10-bit YUV420P10LE 对应容量的 [SharedMemory] 分配、读写与幂等关闭。
     * 触发操作：按三档位帧大小依次创建共享内存、写入首尾哨兵字节并校验回读，随后连续关闭两次。
     * 预期结果：所有档位均可正常映射与回读，关闭后不会抛出异常且重复关闭保持安全幂等。
     */
    @Test
    fun videoAndAudioSlotSizes_allocateReadWriteAndCloseIdempotently() {
        val slotSizes =
            listOf(
                PCM_SLOT_BYTES,
                YUV420_8BIT_1080P_BYTES,
                YUV420_10BIT_4K_BYTES,
            )
        slotSizes.forEachIndexed { index, size ->
            val memory = SharedMemory.create("jp_p0_slot_$index", size)
            try {
                assertEquals(size, memory.size)
                val mapping = memory.mapReadWrite()
                try {
                    mapping.put(0, 0x5A.toByte())
                    mapping.put(size - 1, 0xA5.toByte())
                    assertEquals(0x5A.toByte(), mapping.get(0))
                    assertEquals(0xA5.toByte(), mapping.get(size - 1))
                } finally {
                    SharedMemory.unmap(mapping)
                }
            } finally {
                memory.close()
                memory.close()
            }
        }
    }

    /** 声明测试载荷与三档位媒体槽位字节数常量。 */
    private companion object {
        const val BYTE_MASK = 0xFF
        const val TEST_INPUT_BYTES = 4096
        const val PCM_SLOT_BYTES = 64 * 1024
        const val YUV420_8BIT_1080P_BYTES = 1920 * 1080 * 3 / 2
        const val YUV420_10BIT_4K_BYTES = 3840 * 2160 * 3
    }
}

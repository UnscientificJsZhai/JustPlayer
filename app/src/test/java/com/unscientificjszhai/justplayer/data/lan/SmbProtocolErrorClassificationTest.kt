package com.unscientificjszhai.justplayer.data.lan

import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.session.SMB2GuestSigningRequiredException
import com.unscientificjszhai.justplayer.R
import com.unscientificjszhai.justplayer.ui.lan.connectionError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** 验证 SMBJ 会话认证与共享访问阶段抛出的运行时异常会被正确归类为认证需求或传输错误。 */
class SmbProtocolErrorClassificationTest {
    /** SMB 3 强制签名拒绝访客会话时，应归类为 AuthenticationRequired，从而触发登录提示。 */
    @Test
    fun classifySmbSessionFailure_guestSigningRequired_mapsToAuthenticationRequired() {
        val error = classifySmbSessionFailure(SMB2GuestSigningRequiredException())
        assertTrue(error is AuthenticationRequired)
        assertEquals(R.string.lan_login_failed, connectionError(error))
    }

    /** SMB 会话建立期间底层网络 IO 异常被包装为 SMBRuntimeException 时，应解包还原为原始 IOException。 */
    @Test
    fun classifySmbSessionFailure_wrappedIoException_unwrapsOriginalIo() {
        val io = IOException("connection reset")
        val error = classifySmbSessionFailure(SMBRuntimeException(io))
        assertSame(io, error)
        assertEquals(R.string.lan_connection_failed, connectionError(error))
    }

    /** SMB 会话建立期间抛出非 IO 运行时异常（如找不到认证器或协商失败）时，应归类为 AuthenticationRequired。 */
    @Test
    fun classifySmbSessionFailure_nonIoRuntimeFailure_mapsToAuthenticationRequired() {
        val error = classifySmbSessionFailure(SMBRuntimeException("Could not find a configured authenticator"))
        assertTrue(error is AuthenticationRequired)
    }

    /** 共享访问阶段抛出 SMB2GuestSigningRequiredException 或普通 SMBRuntimeException 时，不应落入通用操作失败。 */
    @Test
    fun classifySmbRuntimeFailure_avoidsGenericOperationFailed() {
        val guestDenied = classifySmbRuntimeFailure(SMB2GuestSigningRequiredException())
        assertTrue(guestDenied is AuthenticationRequired)

        val protocolError = classifySmbRuntimeFailure(SMBRuntimeException("unexpected packet"))
        assertTrue(protocolError !is AuthenticationRequired)
        assertEquals(R.string.lan_connection_failed, connectionError(protocolError))
    }
}

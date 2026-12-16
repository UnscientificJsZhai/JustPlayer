package com.unscientificjszhai.justplayer.core.permissions

/**
 * 在发起局域网连接前检查访问权限。
 *
 * 生产实现为 [LanPermissionManager]；单元测试可用替身控制授权结果。
 */
fun interface LanAccessChecker {
    /** 检查当前能否访问局域网，缺少权限时抛出 [SecurityException]。 */
    fun requireAccess()
}

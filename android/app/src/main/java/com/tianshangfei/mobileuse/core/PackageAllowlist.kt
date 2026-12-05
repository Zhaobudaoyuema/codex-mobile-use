package com.tianshangfei.mobileuse.core

/**
 * App 访问策略:空 allowlist 表示允许所有非空 package;非空时仍做精确白名单匹配。
 * 纯 Kotlin,可 JVM 单测。
 */
class PackageAllowlist(
    private val allowed: Set<String> = emptySet(),
) {
    fun isAllowed(packageName: String): Boolean =
        packageName.isNotBlank() && (allowed.isEmpty() || packageName in allowed)

    /** 是否允许观察(observe)。默认与动作同源严格,后续可放宽为可观察不可操作。 */
    fun isObservable(packageName: String): Boolean = isAllowed(packageName)

    fun allowedPackages(): Set<String> = allowed

    fun allowsAll(): Boolean = allowed.isEmpty()

    companion object {
        /** 从逗号/空白分隔的字符串解析 allowlist。 */
        fun parse(raw: String?): PackageAllowlist {
            if (raw.isNullOrBlank()) return PackageAllowlist(emptySet())
            return PackageAllowlist(
                raw.trim()
                    .split(',', ' ', '\n')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .toSet(),
            )
        }
    }
}

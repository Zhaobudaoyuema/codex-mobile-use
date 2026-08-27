package com.nami.mobileuse.core

/**
 * App allowlist 策略:默认拒绝,仅允许用户显式配置的 package 可操作。
 * 纯 Kotlin,可 JVM 单测。
 */
class PackageAllowlist(
    private val allowed: Set<String> = emptySet(),
) {
    /** 仅当 package 在 allowlist 中才允许执行动作。 */
    fun isAllowed(packageName: String): Boolean = packageName in allowed

    /** 是否允许观察(observe)。默认与动作同源严格,后续可放宽为可观察不可操作。 */
    fun isObservable(packageName: String): Boolean = isAllowed(packageName)

    fun allowedPackages(): Set<String> = allowed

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
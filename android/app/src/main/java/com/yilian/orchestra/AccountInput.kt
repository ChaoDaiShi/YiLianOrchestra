package com.yilian.orchestra

internal data class AccountInputIssue(val field: String, val message: String)

private val accountHandle = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{2,39}")

internal val accountFieldMessages = mapOf(
    "handle" to "账号名须为 3–40 位英文字母、数字、下划线、点或连字符，首位用字母或数字。中文可以填在显示名称。",
    "display_name" to "请填写 1–80 字的显示名称。",
    "password" to "新密码须为 12–256 位。",
    "recovery_code" to "请填写完整的账号恢复码。",
    "device_name" to "当前设备名称格式不受支持。",
)

internal fun validateAccountInput(action: String, handle: String, password: String, displayName: String, recovery: String): AccountInputIssue? {
    val passwordLength = password.codePointCount(0, password.length)
    val name = displayName.trim()
    val field = when {
        !accountHandle.matches(handle.trim()) -> "handle"
        action == "register" && name.codePointCount(0, name.length) !in 1..80 -> "display_name"
        action == "recover" && recovery.trim().length !in 16..256 -> "recovery_code"
        action != "login" && passwordLength !in 12..256 -> "password"
        passwordLength !in 1..256 -> return AccountInputIssue("password", "请输入账号密码。")
        else -> return null
    }
    return AccountInputIssue(field, accountFieldMessages.getValue(field))
}

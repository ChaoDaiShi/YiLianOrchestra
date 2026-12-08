package com.yilian.orchestra

import android.os.Build
import java.io.IOException
import java.net.URI
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal enum class ServiceAddressProblem(val message: String) {
    UNCONFIGURED("这个安装包未配置云端服务。本机事务、日程和提醒可以继续使用。"),
    EMULATOR_ADDRESS("这个安装包使用模拟器专用地址。在手机上使用云端功能需要安装已连接正式服务的版本。"),
}

internal enum class ServiceTransportProblem(val message: String) {
    UNREACHABLE("连接不到服务。请确认设备网络和服务状态后重试。"),
    TIMEOUT("服务响应超时。原输入已保留，可以稍后重试。"),
    TLS("无法验证服务的安全连接。请核对服务地址和 HTTPS 证书。"),
}

internal class ServiceAddressUnavailable(val problem: ServiceAddressProblem) : IOException(problem.message)
internal class ServiceConnectionFailed(val problem: ServiceTransportProblem, cause: IOException) : IOException(problem.message, cause)

internal fun serviceAddressProblem(endpoint: String, emulator: Boolean): ServiceAddressProblem? {
    if (endpoint.isBlank()) return ServiceAddressProblem.UNCONFIGURED
    val host = runCatching { URI.create(endpoint).host }.getOrNull()
    return if (!emulator && host in setOf("10.0.2.2", "10.0.3.2")) ServiceAddressProblem.EMULATOR_ADDRESS else null
}

internal fun isOrchestraEmulator(): Boolean = Build.HARDWARE in setOf("goldfish", "ranchu") ||
    Build.PRODUCT.orEmpty().startsWith("sdk_gphone") || Build.MODEL.orEmpty().startsWith("Android SDK built for")

internal fun serviceTransportProblem(exception: IOException): ServiceTransportProblem? = when (exception) {
    is SocketTimeoutException -> ServiceTransportProblem.TIMEOUT
    is SSLException -> ServiceTransportProblem.TLS
    is UnknownHostException, is NoRouteToHostException, is ConnectException, is SocketException -> ServiceTransportProblem.UNREACHABLE
    else -> null
}

private val greeting = Regex("""^(?:你好|您好|嗨|哈喽|hello|hi)[！!。.，,?？~～\s]*$""", RegexOption.IGNORE_CASE)
internal fun isAssistantGreeting(text: String): Boolean = greeting.matches(text.trim())

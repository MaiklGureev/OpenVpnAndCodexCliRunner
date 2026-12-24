package ru.gureev

import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.URI

internal data class PublicIpResult(val address: String? = null, val error: String? = null)
internal data class PublicIpComparison(val direct: PublicIpResult, val proxied: PublicIpResult?)

internal class PublicIpCheck(
    private val endpoint: URI = URI("https://api.ipify.org/"),
    private val language: AppLanguage = AppLanguage.RUSSIAN,
) {
    fun lookup(proxyPort: Int? = null): PublicIpResult {
        val proxy = if (proxyPort == null) Proxy.NO_PROXY
        else Proxy(Proxy.Type.HTTP, InetSocketAddress(loopback, proxyPort))
        val request = endpoint.toURL().openConnection(proxy) as HttpURLConnection
        return try {
            request.connectTimeout = 8000
            request.readTimeout = 10000
            request.instanceFollowRedirects = false
            request.useCaches = false
            val status = request.responseCode
            if (status != HttpURLConnection.HTTP_OK) {
                PublicIpResult(error = language.text("Сервис вернул HTTP $status", "The service returned HTTP $status"))
            } else {
                val body = request.inputStream.use { it.readNBytes(64) }
                val value = body.toString(Charsets.US_ASCII).trim()
                if (body.size == 64 || ipv4Literal(value) == null) {
                    PublicIpResult(error = language.text("Некорректный ответ сервиса", "Invalid response from the service"))
                }
                else PublicIpResult(address = value)
            }
        } catch (_: SocketTimeoutException) {
            PublicIpResult(error = language.text("Время ожидания истекло", "The request timed out"))
        } catch (failure: IOException) {
            PublicIpResult(error = failure.message ?: language.text("Ошибка подключения", "Connection failed"))
        } finally {
            request.disconnect()
        }
    }
}

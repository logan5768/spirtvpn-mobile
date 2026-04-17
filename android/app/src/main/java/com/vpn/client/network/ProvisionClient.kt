package com.vpn.client.network

import com.vpn.client.model.Hysteria2Config
import com.vpn.client.model.ProcedureStatus
import com.vpn.client.model.VpnConfig
import com.vpn.client.model.YggdrasilConfig
import com.vpn.client.util.ProcedureLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * HTTP client for POST /api/v1/provision.
 *
 * Diagnostics split into two sub-procedures:
 * - httpCall(provision) — network request with classified errors
 * - parseResponse(provision) — JSON parsing with field-level detail
 */
class ProvisionClient(private val baseUrl: String) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    sealed class ProvisionResult {
        data class Success(val config: VpnConfig) : ProvisionResult()
        data class Error(val code: Int, val message: String) : ProvisionResult()
        data class NetworkError(val exception: Exception) : ProvisionResult()
    }

    /**
     * Send 8-digit code to the provision server, parse response into VpnConfig.
     */
    suspend fun provision(code: String): ProvisionResult = withContext(Dispatchers.IO) {
        // ── Sub-procedure 1: HTTP call ──
        val httpResult = executeHttpCall(code)

        when (httpResult) {
            is HttpResult.Success -> {
                // ── Sub-procedure 2: Parse response ──
                parseProvisionResponse(httpResult.body, httpResult.statusCode)
            }
            is HttpResult.HttpError -> {
                httpResult.result
            }
            is HttpResult.NetworkFailure -> {
                httpResult.result
            }
        }
    }

    private sealed class HttpResult {
        data class Success(val body: String, val statusCode: Int) : HttpResult()
        data class HttpError(val result: ProvisionResult.Error) : HttpResult()
        data class NetworkFailure(val result: ProvisionResult.NetworkError) : HttpResult()
    }

    private fun executeHttpCall(code: String): HttpResult {
        val json = JSONObject().put("code", code).toString()
        val body = json.toRequestBody("application/json".toMediaType())
        val url = "$baseUrl/api/v1/provision"

        val request = Request.Builder()
            .url(url)
            .post(body)
            .build()

        val start = System.currentTimeMillis()
        ProcedureLogger.log("httpCall(provision)", ProcedureStatus.START,
            errorDetail = "POST $url, ${json.length} bytes")

        return try {
            val response = client.newCall(request).execute()
            val responseBody = response.body?.string() ?: ""
            val duration = System.currentTimeMillis() - start

            if (!response.isSuccessful) {
                val errorMsg = try {
                    JSONObject(responseBody).optString("error", "unknown")
                } catch (_: Exception) {
                    "http_${response.code}"
                }
                ProcedureLogger.log("httpCall(provision)", ProcedureStatus.FAIL, duration,
                    "HTTP ${response.code}: $errorMsg")
                HttpResult.HttpError(ProvisionResult.Error(response.code, errorMsg))
            } else {
                ProcedureLogger.log("httpCall(provision)", ProcedureStatus.SUCCESS, duration,
                    "HTTP ${response.code}, ${responseBody.length} bytes")
                HttpResult.Success(responseBody, response.code)
            }
        } catch (e: Exception) {
            val duration = System.currentTimeMillis() - start
            val detail = classifyNetworkError(e)
            ProcedureLogger.log("httpCall(provision)", ProcedureStatus.FAIL, duration, detail)
            HttpResult.NetworkFailure(ProvisionResult.NetworkError(e))
        }
    }

    private fun parseProvisionResponse(responseBody: String, statusCode: Int): ProvisionResult {
        val start = System.currentTimeMillis()

        return try {
            val root = JSONObject(responseBody)

            val h2 = root.getJSONObject("hysteria2")
            val h2Server = h2.getString("server")
            val h2Auth = h2.getString("auth")
            val h2Sni = h2.getJSONObject("tls").getString("sni")

            val yg = root.getJSONObject("yggdrasil")
            val ygPeers = buildList {
                val arr = yg.getJSONArray("peers")
                for (i in 0 until arr.length()) add(arr.getString(i))
            }
            val ygProxyHost = yg.getString("proxyHost")
            val ygProxyPort = yg.getInt("proxyPort")

            val config = VpnConfig(
                hysteria2 = Hysteria2Config(server = h2Server, auth = h2Auth, sni = h2Sni),
                yggdrasil = YggdrasilConfig(peers = ygPeers, proxyHost = ygProxyHost, proxyPort = ygProxyPort)
            )

            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("parseResponse(provision)", ProcedureStatus.SUCCESS, duration,
                "h2=$h2Server, ygg=${ygPeers.size} peers")

            ProvisionResult.Success(config)
        } catch (e: JSONException) {
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("parseResponse(provision)", ProcedureStatus.FAIL, duration,
                "JSONException: ${e.message}")
            ProvisionResult.Error(statusCode, "malformed response: ${e.message}")
        } catch (e: Exception) {
            val duration = System.currentTimeMillis() - start
            ProcedureLogger.log("parseResponse(provision)", ProcedureStatus.FAIL, duration,
                "${e.javaClass.simpleName}: ${e.message}")
            ProvisionResult.NetworkError(e)
        }
    }

    /**
     * Classify network exception into human-readable diagnostic message.
     */
    private fun classifyNetworkError(e: Exception): String = when (e) {
        is UnknownHostException -> "DNS failed: ${e.message}"
        is ConnectException -> "server unreachable: ${e.message}"
        is SocketTimeoutException -> "timeout: ${e.message}"
        is SSLException -> "TLS error: ${e.message}"
        else -> "${e.javaClass.simpleName}: ${e.message}"
    }
}

package com.yourapp.internetshare

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

data class SyncResult(
    val status: String,
    val networkType: String,
    val activeDays: Int = 0,
    val warrantyClaimed: Boolean = false,
    val warrantyReason: String? = null
)

data class UserStats(
    val walletBalance: Double = 0.0,
    val activeDays: Int = 0,
    val activeSecondsToday: Int = 0,
    val mb5g: Double = 0.0,
    val mb4g: Double = 0.0,
    val mbHotspot: Double = 0.0,
    val warrantyClaimed: Boolean = false,
    val warrantyStatus: String = "LOCKED", // LOCKED, ELIGIBLE, CLAIMED, REJECTED_WATER_DAMAGE
    val warrantyFeePercent: Int = 30
)

object SupabaseSync {
    private const val SUPABASE_URL = "https://uhfmqbtvquemyrhqnmkh.supabase.co"
    private const val SUPABASE_KEY = "sb_publishable_HLXoPNDZUvQ5SBVbOxC2yw_T859tLWt"

    private fun getDeviceFingerprint(context: Context): String {
        val androidId = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ANDROID_ID
        ) ?: ""
        val raw = "${Build.BRAND}|${Build.MANUFACTURER}|${Build.MODEL}|${Build.HARDWARE}|${Build.BOARD}|$androidId"
        val bytes = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }.take(24)
    }

    suspend fun syncShareSession(
        context: Context,
        userName: String,
        upiId: String,
        ispName: String = "Mobile",
        publicIp: String = ""
    ): SyncResult = withContext(Dispatchers.IO) {
        val deviceId = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ANDROID_ID
        ) ?: "unknown_device"
        val networkType = detectNetworkType(context)
        var finalStatus = if (networkType == "OFFLINE") "OFFLINE" else "ONLINE"

        // Duplicate Public IP Check (1 IP = 1 Phone)
        if (finalStatus == "ONLINE" && publicIp.isNotEmpty()) {
            if (isIpUsedByAnotherDevice(publicIp, deviceId)) {
                finalStatus = "DUPLICATE_IP"
            }
        }

        // Step 1: Naya device register / basic profile upsert (Device Info sirf backend/API mein jayega)
        val profilePayload = JSONObject().apply {
            put("device_id", deviceId)
            put("user_name", userName)
            put("upi_id", upiId)
            put("device_brand", Build.BRAND)
            put("device_model", Build.MODEL)
            put("android_version", "Android ${Build.VERSION.RELEASE}")
            put("device_fingerprint", getDeviceFingerprint(context))
        }
        sendRequest(
            urlStr = "$SUPABASE_URL/rest/v1/proxy_nodes?on_conflict=device_id",
            method = "POST",
            body = profilePayload.toString(),
            preferHeader = "resolution=merge-duplicates"
        )

        // Step 2: Anti-Hack Server RPC Call (24h active day count sirf Supabase karega)
        val rpcPayload = JSONObject().apply {
            put("p_device_id", deviceId)
            put("p_network_type", networkType)
            put("p_isp_name", ispName)
            put("p_public_ip", publicIp)
            put("p_status", finalStatus)
        }
        sendRequest(
            urlStr = "$SUPABASE_URL/rest/v1/rpc/record_node_ping",
            method = "POST",
            body = rpcPayload.toString()
        )

        return@withContext SyncResult(status = finalStatus, networkType = networkType)
    }

    suspend fun fetchMyStats(context: Context): UserStats = withContext(Dispatchers.IO) {
        val rawId = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ANDROID_ID
        ) ?: return@withContext UserStats()
        val deviceId = URLEncoder.encode(rawId, "UTF-8")

        return@withContext try {
            val url = URL(
                "$SUPABASE_URL/rest/v1/proxy_nodes?device_id=eq.$deviceId&select=wallet_balance,active_days,active_seconds_today,mb_used_5g,mb_used_4g,mb_used_hotspot,warranty_claimed,warranty_status,warranty_fee_percent"
            )
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("apikey", SUPABASE_KEY)
                if (!SUPABASE_KEY.startsWith("sb_publishable_")) {
                    setRequestProperty("Authorization", "Bearer $SUPABASE_KEY")
                }
            }

            val text = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()

            val arr = JSONArray(text)
            if (arr.length() > 0) {
                val obj = arr.getJSONObject(0)
                val status = obj.optString("warranty_status", "LOCKED")
                UserStats(
                    walletBalance = obj.optDouble("wallet_balance", 0.0),
                    activeDays = obj.optInt("active_days", 0),
                    activeSecondsToday = obj.optInt("active_seconds_today", 0),
                    mb5g = obj.optDouble("mb_used_5g", 0.0),
                    mb4g = obj.optDouble("mb_used_4g", 0.0),
                    mbHotspot = obj.optDouble("mb_used_hotspot", 0.0),
                    warrantyClaimed = obj.optBoolean("warranty_claimed", status == "CLAIMED"),
                    warrantyStatus = status,
                    warrantyFeePercent = obj.optInt("warranty_fee_percent", 30)
                )
            } else {
                UserStats()
            }
        } catch (e: Exception) {
            UserStats()
        }
    }

    suspend fun submitWarrantyClaim(context: Context, reason: String): Boolean =
        withContext(Dispatchers.IO) {
            val rawId = Settings.Secure.getString(
                context.contentResolver, Settings.Secure.ANDROID_ID
            ) ?: return@withContext false
            val deviceId = URLEncoder.encode(rawId, "UTF-8")

            val payload = JSONObject().apply {
                put("warranty_status", "CLAIMED")
                put("warranty_claimed", true)
                put("warranty_reason", reason)
            }
            val code = sendRequest(
                urlStr = "$SUPABASE_URL/rest/v1/proxy_nodes?device_id=eq.$deviceId&warranty_status=eq.ELIGIBLE",
                method = "PATCH",
                body = payload.toString()
            )
            return@withContext code in 200..299
        }

    private fun isIpUsedByAnotherDevice(publicIp: String, myDeviceId: String): Boolean {
        return try {
            val encodedIp = URLEncoder.encode(publicIp, "UTF-8")
            val encodedId = URLEncoder.encode(myDeviceId, "UTF-8")
            val url = URL(
                "$SUPABASE_URL/rest/v1/proxy_nodes?public_ip=eq.$encodedIp&status=eq.ONLINE&device_id=neq.$encodedId&select=device_id"
            )
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("apikey", SUPABASE_KEY)
                if (!SUPABASE_KEY.startsWith("sb_publishable_")) {
                    setRequestProperty("Authorization", "Bearer $SUPABASE_KEY")
                }
            }
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            JSONArray(text).length() > 0
        } catch (e: Exception) {
            false
        }
    }

    private fun sendRequest(
        urlStr: String,
        method: String,
        body: String,
        preferHeader: String? = null
    ): Int {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("apikey", SUPABASE_KEY)
                if (!SUPABASE_KEY.startsWith("sb_publishable_")) {
                    setRequestProperty("Authorization", "Bearer $SUPABASE_KEY")
                }
                setRequestProperty("Content-Type", "application/json")
                if (preferHeader != null) {
                    setRequestProperty("Prefer", preferHeader)
                }
                doOutput = true
            }
            OutputStreamWriter(conn.outputStream).use { it.write(body) }
            val code = conn.responseCode
            conn.disconnect()
            code
        } catch (e: Exception) {
            e.printStackTrace()
            -1
        }
    }

    private fun detectNetworkType(context: Context): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return "OFFLINE"
        val caps = cm.getNetworkCapabilities(network) ?: return "OFFLINE"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
            else -> "ONLINE"
        }
    }
packageackage

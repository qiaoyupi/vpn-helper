package com.qiaoyujoe.vpnhelper

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.UUID

class SettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("vpn_helper_prefs", Context.MODE_PRIVATE)

    init {
        if (!prefs.getBoolean("migrated_google_bypass_v1", false)) {
            val raw = prefs.getString("bypassRules", null)
            if (raw != null) {
                val cur = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
                var changed = false
                for (d in listOf("*.googleapis.com", "*.google.com")) {
                    if (d !in cur) {
                        cur.add(d)
                        changed = true
                    }
                }
                if (changed) {
                    prefs.edit().putString("bypassRules", cur.joinToString("\n")).apply()
                }
            }
            prefs.edit().putBoolean("migrated_google_bypass_v1", true).apply()
        }
    }

    var profiles: List<ProxyProfile>
        get() {
            val raw = prefs.getString("profiles", null)
            if (raw.isNullOrBlank()) return defaultProfiles()
            return try {
                val arr = JSONArray(raw)
                val list = ArrayList<ProxyProfile>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    list.add(
                        ProxyProfile(
                            id = o.optString("id", UUID.randomUUID().toString()),
                            name = o.optString("name", "默认代理"),
                            host = o.optString("host", "192.168.1.100"),
                            port = o.optInt("port", 8888).coerceIn(1, 65535),
                            mode = ProxyMode.fromName(o.optString("mode")),
                            username = o.optString("username", ""),
                            password = o.optString("password", ""),
                            latencyText = o.optString("latencyText", "未检测"),
                            healthy = o.optBoolean("healthy", true)
                        )
                    )
                }
                if (list.isEmpty()) defaultProfiles() else list
            } catch (_: Exception) {
                defaultProfiles()
            }
        }
        set(value) {
            val arr = JSONArray()
            value.forEach { p ->
                arr.put(JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("host", p.host)
                    put("port", p.port)
                    put("mode", p.mode.name)
                    put("username", p.username)
                    put("password", p.password)
                    put("latencyText", p.latencyText)
                    put("healthy", p.healthy)
                })
            }
            prefs.edit().putString("profiles", arr.toString()).apply()
        }

    var activeProfileId: String
        get() = prefs.getString("activeProfileId", null) ?: profiles.first().id
        set(value) = prefs.edit().putString("activeProfileId", value).apply()

    var sniSniff: Boolean
        get() = prefs.getBoolean("sniSniff", true)
        set(value) = prefs.edit().putBoolean("sniSniff", value).apply()

    var blockQuic: Boolean
        get() = prefs.getBoolean("blockQuic", true)
        set(value) = prefs.edit().putBoolean("blockQuic", value).apply()

    var scope: ProxyScope
        get() = if (prefs.getString("scope", "GLOBAL") == "SELECTED") ProxyScope.SELECTED else ProxyScope.GLOBAL
        set(value) = prefs.edit().putString("scope", value.name).apply()

    var selectedPackages: Set<String>
        get() = prefs.getStringSet("selectedPackages", emptySet()) ?: emptySet()
        set(value) = prefs.edit().putStringSet("selectedPackages", value).apply()

    var bypassRules: List<String>
        get() {
            val raw = prefs.getString("bypassRules", null)
                ?: return listOf(
                    "192.168.*", "10.*", "172.16.*", "127.0.0.1", "localhost",
                    "*.googleapis.com", "*.google.com"
                )
            return raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        }
        set(value) = prefs.edit().putString("bypassRules", value.joinToString("\n")).apply()

    var overlayEnabled: Boolean
        get() = prefs.getBoolean("overlayEnabled", false)
        set(value) = prefs.edit().putBoolean("overlayEnabled", value).apply()

    var darkTheme: Boolean
        get() = prefs.getBoolean("darkTheme", true)
        set(value) = prefs.edit().putBoolean("darkTheme", value).apply()

    fun activeProfile(): ProxyProfile {
        val list = profiles
        return list.firstOrNull { it.id == activeProfileId } ?: list.first()
    }

    fun upsertProfile(profile: ProxyProfile) {
        val list = profiles.toMutableList()
        val idx = list.indexOfFirst { it.id == profile.id }
        if (idx >= 0) list[idx] = profile else list.add(0, profile)
        profiles = list
        activeProfileId = profile.id
    }

    fun deleteProfile(id: String) {
        val list = profiles.filterNot { it.id == id }
        if (list.isNotEmpty()) {
            profiles = list
            if (activeProfileId == id) activeProfileId = list.first().id
        }
    }

    fun exportConfigJson(): String {
        val root = JSONObject()
        root.put("version", 1)
        root.put("activeProfileId", activeProfileId)
        root.put("sniSniff", sniSniff)
        root.put("blockQuic", blockQuic)
        root.put("scope", scope.name)
        root.put("selectedPackages", JSONArray(selectedPackages.toList()))
        root.put("bypassRules", JSONArray(bypassRules))
        val profArr = JSONArray()
        profiles.forEach { p ->
            profArr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("host", p.host)
                put("port", p.port)
                put("mode", p.mode.name)
                put("username", p.username)
                put("password", p.password)
            })
        }
        root.put("profiles", profArr)
        return root.toString(2)
    }

    fun importConfigJson(raw: String): Int {
        val root = JSONObject(raw.trim())
        val imported = mutableListOf<ProxyProfile>()
        val profArr = root.optJSONArray("profiles")
        if (profArr != null) {
            for (i in 0 until profArr.length()) {
                val o = profArr.getJSONObject(i)
                val host = o.optString("host").trim()
                val port = o.optInt("port", 0)
                if (host.isNotEmpty() && port in 1..65535) {
                    imported.add(
                        ProxyProfile(
                            id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                            name = o.optString("name").ifBlank { "$host:$port" },
                            host = host,
                            port = port,
                            mode = ProxyMode.fromName(o.optString("mode")),
                            username = o.optString("username", ""),
                            password = o.optString("password", "")
                        )
                    )
                }
            }
        }
        if (imported.isNotEmpty()) {
            profiles = imported
            val wantedId = root.optString("activeProfileId")
            activeProfileId = if (imported.any { it.id == wantedId }) wantedId else imported.first().id
        }
        if (root.has("sniSniff")) sniSniff = root.optBoolean("sniSniff", true)
        if (root.has("blockQuic")) blockQuic = root.optBoolean("blockQuic", true)
        if (root.has("scope")) {
            scope = if (root.optString("scope") == "SELECTED") ProxyScope.SELECTED else ProxyScope.GLOBAL
        }
        root.optJSONArray("selectedPackages")?.let { arr ->
            val pkgs = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { pkgs.add(it) }
            }
            selectedPackages = pkgs
        }
        root.optJSONArray("bypassRules")?.let { arr ->
            val rules = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { rules.add(it) }
            }
            if (rules.isNotEmpty()) bypassRules = rules
        }
        return imported.size
    }

    companion object {
        private fun defaultProfiles(): List<ProxyProfile> = listOf(
            ProxyProfile("p-charles", "Charles 默认", "192.168.1.100", 8888, ProxyMode.HTTP)
        )

        fun parseProxyUri(rawInput: String): ProxyProfile? {
            val trimmed = rawInput.trim()
            if (trimmed.isEmpty()) return null
            val normalized = if ("://" in trimmed) trimmed else "http://$trimmed"
            return try {
                val uri = URI(normalized)
                val host = uri.host ?: return null
                val port = if (uri.port > 0) uri.port else return null
                val mode = when (uri.scheme?.lowercase()) {
                    "socks", "socks5" -> ProxyMode.SOCKS5
                    "tcp" -> ProxyMode.TCP
                    else -> ProxyMode.HTTP
                }
                val userInfo = uri.userInfo ?: ""
                val parts = userInfo.split(":", limit = 2)
                val user = parts.getOrElse(0) { "" }
                val pass = parts.getOrElse(1) { "" }
                ProxyProfile(
                    id = UUID.randomUUID().toString(),
                    name = "扫码 · $host",
                    host = host,
                    port = port.coerceIn(1, 65535),
                    mode = mode,
                    username = user,
                    password = pass
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

package com.a0soft.gphone.camonitor.data.webrtc

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.webrtc.PeerConnection

data class TurnConfig(
    val urls: String = "",
    val username: String = "",
    val password: String = "",
    val forceRelay: Boolean = false
) {
    fun parsedUrls(): List<String> = urls.split(',', '\n', ';')
        .map { it.trim() }.filter { it.isNotEmpty() }
    fun validate() {
        val entries = parsedUrls()
        require(entries.size <= 8) { "Maximum 8 TURN URLs allowed" }
        require(entries.all { it.startsWith("turn:") || it.startsWith("turns:") }) {
            "TURN URLs must begin turn: or turns:"
        }
        require(entries.isEmpty() || (username.isNotBlank() && password.isNotBlank())) {
            "TURN username and password required"
        }
        require(!forceRelay || entries.isNotEmpty()) { "Specify TURN before forcing relay" }
    }
}
class TurnConfigRepository(private val context: Context) {
    private val prefs by lazy {
        val key = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            context, "cammonitor_remote_turn", key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }
    fun load(): TurnConfig = TurnConfig(
        prefs.getString("urls", "") ?: "",
        prefs.getString("username", "") ?: "",
        prefs.getString("password", "") ?: "",
        prefs.getBoolean("force_relay", false)
    )
    fun save(config: TurnConfig) {
        config.validate()
        check(prefs.edit()
            .putString("urls", config.urls)
            .putString("username", config.username)
            .putString("password", config.password)
            .putBoolean("force_relay", config.forceRelay)
            .commit()) { "Failed to save TURN configuration" }
    }
    fun iceServers(config: TurnConfig): List<PeerConnection.IceServer> {
        config.validate()
        val list = mutableListOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
        )
        if (config.parsedUrls().isNotEmpty()) {
            list.add(PeerConnection.IceServer.builder(config.parsedUrls())
                .setUsername(config.username).setPassword(config.password).createIceServer())
        }
        return list
    }
}

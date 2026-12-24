package com.carlink.ocbm

import android.content.SharedPreferences
import androidx.core.content.edit
import java.util.Locale
import org.json.JSONObject

internal data class OcbmPhone(val address: String, val name: String)

internal data class OcbmPhones(
    val bonded: List<OcbmPhone> = emptyList(),
    val activeAddress: String? = null,
    val activeName: String? = null,
    val loaded: Boolean = false,
    val refreshing: Boolean = false,
    val refreshFailed: Boolean = false,
    val actionInProgress: Boolean = false,
    val feedback: String? = null,
)

private val bluetoothAddressPattern = Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}")

internal fun ocbmBluetoothAddress(value: String): String? =
    value.trim().uppercase(Locale.ROOT).takeIf(bluetoothAddressPattern::matches)

/** The adapter owns bond membership. The local cache only adds labels to those bonds. */
internal class OcbmPhoneDirectory(
    private val nameCache: SharedPreferences?,
    private val changed: (OcbmPhones) -> Unit,
) {
    private val names = nameCache?.all.orEmpty().mapNotNull { (key, value) ->
        val address = ocbmBluetoothAddress(key) ?: return@mapNotNull null
        val name = value as? String ?: return@mapNotNull null
        address to name
    }.toMap().toMutableMap()

    @Volatile
    var snapshot = OcbmPhones()
        private set

    @Synchronized
    fun setRefreshing() {
        publish(snapshot.copy(refreshing = true, refreshFailed = false))
    }

    /** Missing or malformed replies leave the previous successful list visible. */
    @Synchronized
    fun applyAdapterInfo(json: String?): Boolean {
        val devices = json?.let { runCatching { JSONObject(it).optJSONArray("devices") }.getOrNull() }
        val addresses = devices?.let { array ->
            (0 until array.length()).mapNotNull { index ->
                (array.opt(index) as? String)?.let(::ocbmBluetoothAddress)
            }.distinct().takeIf { it.isNotEmpty() || array.length() == 0 }
        }
        if (addresses == null) {
            publish(snapshot.copy(refreshing = false, refreshFailed = true))
            return false
        }
        publish(snapshot.copy(bonded = addresses.map(::phone), loaded = true, refreshing = false, refreshFailed = false))
        return true
    }

    @Synchronized
    fun updateIdentity(json: String): Boolean {
        if (json.isBlank()) {
            clearIdentity()
            return false
        }
        val record = runCatching { JSONObject(json) }.getOrNull() ?: return false
        val address = (record.opt("deviceID") as? String)?.let(::ocbmBluetoothAddress)
        val name = (record.opt("name") as? String)?.trim()?.take(80)?.takeIf(String::isNotBlank)
        if (address == null && name == null) return false
        if (address != null && name != null && names[address] != name) {
            names[address] = name
            nameCache?.edit { putString(address, name) }
        }
        val activeName = name ?: address?.let(names::get)
        val activeChanged = snapshot.activeAddress != address || snapshot.activeName != activeName
        publish(snapshot.copy(
            bonded = snapshot.bonded.map { phone(it.address) },
            activeAddress = address,
            activeName = activeName,
            feedback = if (activeChanged) null else snapshot.feedback,
        ))
        return activeChanged
    }

    @Synchronized
    fun clearIdentity() {
        publish(snapshot.copy(activeAddress = null, activeName = null))
    }

    @Synchronized
    fun beginAction(): Boolean {
        if (snapshot.actionInProgress) return false
        publish(snapshot.copy(actionInProgress = true, feedback = null))
        return true
    }

    @Synchronized
    fun finishAction(feedback: String?) {
        publish(snapshot.copy(actionInProgress = false, feedback = feedback))
    }

    @Synchronized
    fun expireFeedback(previous: String) {
        if (snapshot.feedback == previous) {
            publish(snapshot.copy(feedback = "Pairing window closed. Tap Pair new iPhone to reopen it."))
        }
    }

    @Synchronized
    fun forget(address: String) {
        names.remove(address)
        nameCache?.edit { remove(address) }
        publish(snapshot.copy(bonded = snapshot.bonded.filterNot { it.address == address }))
    }

    private fun phone(address: String): OcbmPhone =
        OcbmPhone(address, names[address] ?: "iPhone · ${address.takeLast(5)}")

    private fun publish(state: OcbmPhones) {
        if (state == snapshot) return
        snapshot = state
        changed(state)
    }
}

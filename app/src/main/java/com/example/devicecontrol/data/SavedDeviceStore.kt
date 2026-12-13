package com.example.devicecontrol.data

import android.content.Context
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

data class SavedDevice(
    val goodsId: String,
    val id: String? = null,
    val goodsName: String = "",
    val originalGoodsName: String? = null,
    val rawUrl: String? = null,
    val sn: String? = null,
    val imei: String? = null,
    val skuIds: List<String> = emptyList(),
    val deviceType: String? = null,
    val categoryName: String? = null,
    val savedAt: Long = System.currentTimeMillis(),
) {
    fun toDeviceItem(): DeviceItem = DeviceItem(
        goodsId = goodsId,
        goodsName = goodsName,
        id = id ?: goodsId,
        categoryName = categoryName,
        deviceType = deviceType,
        originalGoodsName = originalGoodsName ?: goodsName,
    )
}

class SavedDeviceStore(context: Context) {
    private val prefs = context.getSharedPreferences("saved_devices", Context.MODE_PRIVATE)
    private val moshi = Moshi.Builder()
        .add(LenientStringJsonAdapter())
        .add(KotlinJsonAdapterFactory())
        .build()
    private val adapter = moshi.adapter<List<SavedDevice>>(
        Types.newParameterizedType(List::class.java, SavedDevice::class.java),
    )
    private val customNameAdapter = moshi.adapter<Map<String, String>>(
        Types.newParameterizedType(Map::class.java, String::class.java, String::class.java),
    )

    fun list(): List<SavedDevice> {
        val raw = prefs.getString(KEY_DEVICES, null) ?: return emptyList()
        return runCatching { adapter.fromJson(raw).orEmpty() }.getOrDefault(emptyList())
    }

    fun upsert(device: SavedDevice) {
        val next = listOf(device) + list().filterNot { it.goodsId == device.goodsId }
        prefs.edit().putString(KEY_DEVICES, adapter.toJson(next)).apply()
    }

    fun remove(goodsId: String) {
        val next = list().filterNot { it.goodsId == goodsId }
        prefs.edit().putString(KEY_DEVICES, adapter.toJson(next)).apply()
    }

    fun customNames(): Map<String, String> {
        val raw = prefs.getString(KEY_CUSTOM_NAMES, null) ?: return emptyMap()
        return runCatching { customNameAdapter.fromJson(raw).orEmpty() }.getOrDefault(emptyMap())
    }

    fun saveCustomName(goodsId: String, newName: String) {
        val trimmed = newName.trim()
        if (goodsId.isBlank() || trimmed.isBlank()) return
        val nextNames = customNames().toMutableMap().apply { put(goodsId, trimmed) }
        val currentDevices = list()
        val updatedDevices = if (currentDevices.any { it.goodsId == goodsId }) {
            currentDevices.map { entry ->
                if (entry.goodsId == goodsId) {
                    entry.copy(
                        goodsName = trimmed,
                        originalGoodsName = entry.originalGoodsName ?: entry.goodsName,
                    )
                } else {
                    entry
                }
            }
        } else {
            null
        }
        prefs.edit().apply {
            putString(KEY_CUSTOM_NAMES, customNameAdapter.toJson(nextNames))
            if (updatedDevices != null) {
                putString(KEY_DEVICES, adapter.toJson(updatedDevices))
            }
        }.apply()
    }

    private companion object {
        const val KEY_DEVICES = "devices"
        const val KEY_CUSTOM_NAMES = "custom_names"
    }
}

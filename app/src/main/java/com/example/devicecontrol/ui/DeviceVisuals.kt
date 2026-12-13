package com.example.devicecontrol.ui

import androidx.annotation.DrawableRes
import androidx.compose.ui.graphics.Color
import com.example.devicecontrol.R
import com.example.devicecontrol.data.DeviceItem

enum class DeviceVisualKind {
    WATER_COLD,
    WATER_HOT,
    WASHER,
    SHOWER,
}

data class DeviceVisualStyle(
    val kind: DeviceVisualKind,
    @DrawableRes val iconRes: Int,
    val iconTint: Color,
    val containerColor: Color,
    val contentDescription: String,
)

private val WASHER_KEYWORDS = listOf("洗衣", "波轮", "滚筒", "洗烘", "烘干", "干衣", "脱水", "洗鞋", "washer", "laundry")
private val SHOWER_KEYWORDS = listOf("淋浴", "沐浴", "洗浴", "浴室", "花洒", "洗澡", "澡堂", "澡", "shower", "bath")
private val HOT_WATER_KEYWORDS = listOf("热水", "开水", "沸水", "烫水")
private val COLD_WATER_KEYWORDS = listOf("直饮", "冷水", "常温", "净水", "冰水", "纯水", "温水")

fun classifyDeviceVisualKind(
    goodsName: String,
    categoryName: String? = null,
    deviceType: String? = null,
    originalName: String? = null,
): DeviceVisualKind {
    val primary = listOfNotNull(goodsName, categoryName, deviceType)
        .joinToString(" ")
        .lowercase()
    matchKeywords(primary)?.let { return it }

    val fallback = originalName.orEmpty().lowercase()
    if (fallback.isNotBlank()) {
        matchKeywords(fallback)?.let { return it }
    }
    return DeviceVisualKind.WATER_COLD
}

private fun matchKeywords(text: String): DeviceVisualKind? {
    if (text.isBlank()) return null
    if (WASHER_KEYWORDS.any { it in text }) return DeviceVisualKind.WASHER
    if (SHOWER_KEYWORDS.any { it in text }) return DeviceVisualKind.SHOWER
    if (HOT_WATER_KEYWORDS.any { it in text }) return DeviceVisualKind.WATER_HOT
    if (COLD_WATER_KEYWORDS.any { it in text }) return DeviceVisualKind.WATER_COLD
    return null
}

fun resolveDeviceVisualStyle(
    device: DeviceItem,
    categoryName: String? = device.categoryName,
    deviceType: String? = device.deviceType,
    originalName: String? = device.originalGoodsName,
): DeviceVisualStyle {
    return when (
        classifyDeviceVisualKind(
            goodsName = device.goodsName,
            categoryName = categoryName,
            deviceType = deviceType,
            originalName = originalName,
        )
    ) {
        DeviceVisualKind.WATER_COLD -> DeviceVisualStyle(
            kind = DeviceVisualKind.WATER_COLD,
            iconRes = R.drawable.ic_device_water_dispenser,
            iconTint = Color(0xFF1976D2),
            containerColor = Color(0xFFE5F1FF),
            contentDescription = "直饮水",
        )
        DeviceVisualKind.WATER_HOT -> DeviceVisualStyle(
            kind = DeviceVisualKind.WATER_HOT,
            iconRes = R.drawable.ic_device_water_dispenser,
            iconTint = Color(0xFFD32F2F),
            containerColor = Color(0xFFFDEAEA),
            contentDescription = "热水",
        )
        DeviceVisualKind.WASHER -> DeviceVisualStyle(
            kind = DeviceVisualKind.WASHER,
            iconRes = R.drawable.ic_device_washer,
            iconTint = Color(0xFF00796B),
            containerColor = Color(0xFFE3F4F1),
            contentDescription = "洗衣机",
        )
        DeviceVisualKind.SHOWER -> DeviceVisualStyle(
            kind = DeviceVisualKind.SHOWER,
            iconRes = R.drawable.ic_device_shower,
            iconTint = Color(0xFF5E5CE6),
            containerColor = Color(0xFFECECFF),
            contentDescription = "沐浴",
        )
    }
}

package com.example.devicecontrol.data

import android.net.Uri
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import org.json.JSONObject
import retrofit2.Response
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.util.concurrent.TimeUnit

class AppRepository internal constructor(
    private val readTokenValue: () -> String?,
    private val saveTokenValue: (String) -> Unit,
    private val readPhoneValue: () -> String?,
    private val savePhoneValue: (String) -> Unit,
    private val listOrderHistory: () -> List<OrderHistoryItem>,
    private val addOrderHistory: (OrderHistoryItem) -> Unit,
    private val listSavedDevices: () -> List<SavedDevice>,
    private val upsertSavedDevice: (SavedDevice) -> Unit,
    private val removeSavedDeviceById: (String) -> Unit,
    private val api: DeviceApi,
    private val readCustomNames: () -> Map<String, String> = { emptyMap() },
    private val saveCustomNameValue: (String, String) -> Unit = { _, _ -> },
) {
    constructor(
        tokenStore: TokenStore,
        orderHistoryStore: OrderHistoryStore,
        savedDeviceStore: SavedDeviceStore,
    ) : this(
        readTokenValue = tokenStore::readToken,
        saveTokenValue = tokenStore::saveToken,
        readPhoneValue = tokenStore::readPhone,
        savePhoneValue = tokenStore::savePhone,
        listOrderHistory = orderHistoryStore::list,
        addOrderHistory = orderHistoryStore::add,
        listSavedDevices = savedDeviceStore::list,
        upsertSavedDevice = savedDeviceStore::upsert,
        removeSavedDeviceById = savedDeviceStore::remove,
        api = createApi(ApiConfig.BASE_URL, createDefaultClient(tokenStore::readToken)),
        readCustomNames = savedDeviceStore::customNames,
        saveCustomNameValue = savedDeviceStore::saveCustomName,
    )

    fun localToken(): String? = readTokenValue()

    fun localPhone(): String? = readPhoneValue()

    fun orderHistory(): List<OrderHistoryItem> = listOrderHistory()

    fun savedDevices(): List<SavedDevice> = listSavedDevices()

    fun customDeviceNames(): Map<String, String> = readCustomNames()

    fun renameDevice(goodsId: String, newName: String) {
        val trimmed = newName.trim()
        if (goodsId.isBlank() || trimmed.isBlank()) return
        saveCustomNameValue(goodsId, trimmed)
    }

    fun removeSavedDevice(goodsId: String) {
        removeSavedDeviceById(goodsId)
    }

    suspend fun sendCode(phone: String) {
        api.sendCode(phone = phone).throwIfFailed()
    }

    suspend fun login(phone: String, code: String): String {
        val token = api.login(phone = phone, verify = code).requireData().token
            ?: error("登录成功但未返回 token")
        saveTokenValue(token)
        savePhoneValue(phone)
        return token
    }

    suspend fun queryBalance(): BalanceData {
        val token = requireToken()
        return api.queryBalance(token).requireData()
    }

    suspend fun latestDevices(): List<DeviceItem> {
        val token = requireToken()
        return api.getLatestUsed(token = token)
            .also { it.throwIfFailed() }
            .data
            .orEmpty()
    }

    suspend fun unlockDevice(
        device: DeviceItem,
        onStep: suspend (String) -> Unit,
    ): UnlockResult {
        val token = requireToken()
        val goodsId = device.goodsId ?: device.id ?: error("设备缺少 goodsId")

        onStep("正在获取 SKU")
        val skuId = api.goodsid2sku(goodsId = goodsId, token = token)
            .also { it.throwIfFailed() }
            .data
            .orEmpty()
            .firstOrNull()
            ?.skuId
            ?: error("未获取到 skuId")

        onStep("正在获取 IMEI")
        val imei = api.getImei(goodsId = goodsId, token = token).requireData().imei
            ?: error("未获取到 imei")

        onStep("正在检查积分")
        api.useIntergral(token).throwIfFailed()

        onStep("正在开通后付")
        api.addUserAfterPayChannel(token = token).throwIfFailed()

        onStep("正在检查位置风控")
        api.isCheckLocation(imei = imei, token = token).throwIfFailed()

        onStep("正在启动解锁")
        val unlock = api.unlockWater(
            skuId = skuId,
            promotions = PROMOTIONS,
            token = token,
        ).requireData()

        val orderNo = unlock.orderNo ?: error("未获取到订单号")
        onStep("设备已启动，等待使用结束")

        var lastStatus: SyncData
        do {
            delay(1000)
            lastStatus = api.syncWater(skuId = skuId, token = token).requireData()
            onStep("设备工作中，正在等待完成")
        } while (lastStatus.workStatus == 2)

        val finalOrderNo = lastStatus.identify ?: orderNo
        onStep("正在创建后付订单")
        val orderId = api.createAfterPay(orderNo = finalOrderNo, token = token).requireData().orderId
            ?: error("未获取到 orderId")

        onStep("正在查询订单详情")
        val detail = api.orderDetail(orderId = orderId, token = token).requireData()
        val ticketCost = detail.promotionList.firstOrNull { it.promotionType == 4 }?.discountAmount ?: "-"
        val integralCost = detail.promotionList.firstOrNull { it.promotionType == 8 }?.discountAmount ?: "-"
        val otherPromotions = detail.promotionList
            .filter { it.promotionType != 4 && it.promotionType != 8 }
            .map {
                PromotionSummary(
                    promotionType = it.promotionType,
                    discountAmount = it.discountAmount,
                )
            }

        val result = UnlockResult(
            orderNo = finalOrderNo,
            orderId = orderId,
            originPrice = detail.tradeOrderItem.firstOrNull()?.originPrice ?: "-",
            ticketCost = ticketCost,
            integralCost = integralCost,
            otherPromotions = otherPromotions,
            completedAt = System.currentTimeMillis(),
        )
        addOrderHistory(
            OrderHistoryItem(
                orderNo = result.orderNo,
                orderId = result.orderId,
                goodsName = device.goodsName.ifBlank { "未命名设备" },
                originPrice = result.originPrice,
                ticketCost = result.ticketCost,
                integralCost = result.integralCost,
                otherPromotions = result.otherPromotions,
                completedAt = result.completedAt,
            ),
        )
        return result
    }

    /**
     * Resolves a scanned QR code or manual link to a device and saves it locally.
     */
    suspend fun addDeviceFromScan(
        rawText: String,
        knownDevices: List<DeviceItem>,
    ): SavedDevice {
        val token = requireToken()
        val parsed = parseQrParameters(rawText)

        var resolvedId: String? = null
        var resolvedGoodsId: String? = null
        var resolvedName = ""
        var deviceType: String? = null
        var categoryName: String? = null
        var resolvedImei: String? = null
        var scanError: String? = null

        val scanFields = buildMap {
            parsed.nqtParam?.let { put("NQT", it) }
            parsed.sn?.let { put("SN", it) }
            parsed.imeiParam?.let { put("IMEI", it) }
            if (isEmpty() && parsed.trimmedRaw.isNotBlank()) {
                put("NQT", parsed.trimmedRaw)
            }
        }
        if (scanFields.isNotEmpty()) {
            val scanResult = readRawJson { api.scanDeviceV2(scanFields + ("token" to token)) }
            val data = scanResult.data
            if (data != null) {
                resolvedGoodsId = data.optString("goodsId").ifBlank { data.optString("id") }.takeIf { it.isNotBlank() }
                resolvedId = data.optString("id").takeIf { it.isNotBlank() } ?: resolvedGoodsId
                categoryName = data.optString("categoryName").takeIf { it.isNotBlank() }
                deviceType = data.optString("type").takeIf { it.isNotBlank() }
                resolvedName = listOf("goodsName", "name", "deviceName", "categoryName")
                    .firstNotNullOfOrNull { key -> data.optString(key).takeIf { it.isNotBlank() } }
                    .orEmpty()
            } else {
                scanError = scanResult.errorMessage
            }
        }

        if (resolvedGoodsId == null && !parsed.queryGoodsId.isNullOrBlank()) {
            resolvedGoodsId = parsed.queryGoodsId
            resolvedId = parsed.queryGoodsId
        }

        val hardwareId = parsed.sn ?: parsed.imeiParam
        if (resolvedGoodsId == null && !hardwareId.isNullOrBlank()) {
            val candidates = knownDevices.ifEmpty { runCatching { latestDevices() }.getOrDefault(emptyList()) }
            for (candidate in candidates) {
                val candidateGoodsId = candidate.goodsId ?: candidate.id ?: continue
                val imei = runCatching { api.getImei(goodsId = candidateGoodsId, token = token).data?.imei }.getOrNull()
                if (imei == hardwareId) {
                    resolvedGoodsId = candidateGoodsId
                    resolvedId = candidate.id ?: candidateGoodsId
                    resolvedName = candidate.goodsName
                    resolvedImei = imei
                    break
                }
            }
        }

        val finalGoodsId = resolvedGoodsId ?: error(scanError ?: "未能识别该设备二维码")
        val enriched = fetchDetailsInternal(
            goodsId = finalGoodsId,
            token = token,
            fallbackName = resolvedName,
            fallbackImei = resolvedImei,
        )
        val serverName = enriched.name.ifBlank { "未命名设备" }
        val customName = readCustomNames()[finalGoodsId]?.takeIf { it.isNotBlank() }

        val saved = SavedDevice(
            goodsId = finalGoodsId,
            id = resolvedId ?: finalGoodsId,
            goodsName = customName ?: serverName,
            originalGoodsName = serverName,
            rawUrl = parsed.trimmedRaw.takeIf { it.isNotBlank() },
            sn = parsed.sn ?: parsed.imeiParam,
            imei = enriched.imei,
            skuIds = enriched.skuIds,
            deviceType = deviceType ?: enriched.deviceType,
            categoryName = categoryName ?: enriched.categoryName,
            savedAt = System.currentTimeMillis(),
        )
        upsertSavedDevice(saved)
        return saved
    }

    /**
     * Loads up-to-date details (IMEI, SKUs, name) for a device shown in the control list.
     */
    suspend fun fetchDeviceDetails(
        device: DeviceItem,
        existing: SavedDevice?,
    ): SavedDevice {
        val goodsId = device.goodsId ?: device.id ?: error("设备缺少 goodsId")
        val customName = readCustomNames()[goodsId]?.takeIf { it.isNotBlank() }
        val token = readTokenValue()?.takeIf { it.isNotBlank() }
        if (token == null) {
            return existing ?: SavedDevice(
                goodsId = goodsId,
                id = device.id ?: goodsId,
                goodsName = customName ?: device.goodsName,
                originalGoodsName = device.originalGoodsName ?: device.goodsName.takeIf { it.isNotBlank() },
                categoryName = device.categoryName,
                deviceType = device.deviceType,
            )
        }

        val fallbackOriginal = existing?.originalGoodsName
            ?: device.originalGoodsName
            ?: existing?.goodsName?.takeIf { it.isNotBlank() && customName == null }
            ?: device.goodsName
        val enriched = fetchDetailsInternal(
            goodsId = goodsId,
            token = token,
            fallbackName = fallbackOriginal,
            fallbackImei = existing?.imei,
        )
        val resolvedOriginal = enriched.name.takeIf { it.isNotBlank() }
            ?: fallbackOriginal.takeIf { it.isNotBlank() }
        val merged = SavedDevice(
            goodsId = goodsId,
            id = existing?.id ?: device.id ?: goodsId,
            goodsName = customName ?: resolvedOriginal ?: "未命名设备",
            originalGoodsName = resolvedOriginal,
            rawUrl = existing?.rawUrl,
            sn = existing?.sn ?: enriched.imei,
            imei = enriched.imei,
            skuIds = enriched.skuIds.ifEmpty { existing?.skuIds.orEmpty() },
            deviceType = existing?.deviceType ?: enriched.deviceType ?: device.deviceType,
            categoryName = existing?.categoryName ?: enriched.categoryName ?: device.categoryName,
            savedAt = existing?.savedAt ?: System.currentTimeMillis(),
        )
        if (existing != null) {
            upsertSavedDevice(merged)
        }
        return merged
    }

    private data class EnrichedDetails(
        val name: String,
        val imei: String?,
        val skuIds: List<String>,
        val categoryName: String?,
        val deviceType: String?,
    )

    private suspend fun fetchDetailsInternal(
        goodsId: String,
        token: String,
        fallbackName: String,
        fallbackImei: String?,
    ): EnrichedDetails = coroutineScope {
        val detailDeferred = async {
            readRawJson { api.getNormalDetailsRaw(goodsId = goodsId, token = token) }.data
        }
        val skuDeferred = async {
            runCatching {
                api.goodsid2sku(goodsId = goodsId, token = token)
                    .also { it.throwIfFailed() }
                    .data
                    .orEmpty()
                    .mapNotNull { it.skuId?.takeIf(String::isNotBlank) }
            }.getOrDefault(emptyList())
        }
        val detailObj = detailDeferred.await()
        val imei = nonNullJsonString(detailObj, "imei") ?: fallbackImei
        val detailName = listOf("goodsName", "name", "deviceName")
            .firstNotNullOfOrNull { key -> nonNullJsonString(detailObj, key) }
        val detailCategory = listOf("categoryName", "category")
            .firstNotNullOfOrNull { key -> nonNullJsonString(detailObj, key) }
        val detailType = listOf("type", "deviceType")
            .firstNotNullOfOrNull { key -> nonNullJsonString(detailObj, key) }

        EnrichedDetails(
            name = detailName ?: fallbackName,
            imei = imei,
            skuIds = skuDeferred.await(),
            categoryName = detailCategory,
            deviceType = detailType,
        )
    }

    private data class RawJsonResult(
        val data: JSONObject?,
        val errorMessage: String?,
    )

    private suspend fun readRawJson(
        call: suspend () -> Response<ResponseBody>,
    ): RawJsonResult {
        return runCatching {
            val response = call()
            val raw = (if (response.isSuccessful) response.body()?.string() else response.errorBody()?.string()).orEmpty()
            val json = runCatching { JSONObject(raw) }.getOrNull()
            val code = if (json != null && !json.isNull("code")) {
                json.opt("code")?.toString()?.trim()?.toIntOrNull()
            } else {
                null
            }
            val succeeded = response.isSuccessful && ApiEnvelope.isSuccessCode(code)
            val dataObj = if (succeeded) json?.optJSONObject("data") else null
            val msg = nonNullJsonString(json, "message")
                ?: nonNullJsonString(json, "msg")
                ?: if (!succeeded) "请求失败 (HTTP ${response.code()})" else null
            RawJsonResult(data = dataObj, errorMessage = msg)
        }.getOrElse { error ->
            RawJsonResult(data = null, errorMessage = error.message ?: "网络请求失败")
        }
    }

    private fun nonNullJsonString(json: JSONObject?, key: String): String? {
        if (json == null || json.isNull(key)) return null
        return json.optString(key, "").takeIf { it.isNotBlank() }
    }

    private fun parseQrParameters(rawText: String): ParsedQrParams {
        val trimmed = rawText.trim()
        val firstQuestion = trimmed.indexOf('?')
        val normalized = if (firstQuestion >= 0) {
            trimmed.substring(0, firstQuestion + 1) +
                trimmed.substring(firstQuestion + 1).replace('?', '&')
        } else {
            trimmed
        }
        val uri = runCatching { Uri.parse(normalized) }.getOrNull()
        val queryParams = buildMap {
            if (uri != null && uri.isHierarchical) {
                uri.queryParameterNames.forEach { name ->
                    val value = uri.getQueryParameter(name)?.trim()
                    if (!value.isNullOrEmpty()) {
                        put(name.lowercase(), value)
                    }
                }
            }
        }
        return ParsedQrParams(
            trimmedRaw = trimmed,
            sn = queryParams["sn"],
            nqtParam = queryParams["nqt"],
            imeiParam = queryParams["imei"],
            queryGoodsId = queryParams["goodsid"],
        )
    }

    private data class ParsedQrParams(
        val trimmedRaw: String,
        val sn: String?,
        val nqtParam: String?,
        val imeiParam: String?,
        val queryGoodsId: String?,
    )

    private fun requireToken(): String = readTokenValue()?.takeIf { it.isNotBlank() }
        ?: error("请先登录")

    internal companion object {
        const val PROMOTIONS =
            """[{"assetId":"0","oldPromotionId":"","orgId":"0","promotionId":"0","promotionType":"-6"},{"assetId":"0","oldPromotionId":"","orgId":"0","promotionId":"0","promotionType":"-7"},{"assetId":"0","oldPromotionId":"0","orgId":"0","promotionId":"0","promotionType":"8"}]"""

        fun createMoshi(): Moshi = Moshi.Builder()
            .add(ApiEnvelopeJsonAdapterFactory())
            .add(LenientListJsonAdapterFactory())
            .add(EmptyDataJsonAdapter())
            .add(LenientStringJsonAdapter())
            .add(KotlinJsonAdapterFactory())
            .build()

        fun createDefaultClient(tokenProvider: () -> String?): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .addInterceptor(HeaderInterceptor(tokenProvider))
            .build()

        fun createApi(
            baseUrl: String,
            client: OkHttpClient,
        ): DeviceApi = Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(client)
            .addConverterFactory(MoshiConverterFactory.create(createMoshi()))
            .build()
            .create(DeviceApi::class.java)
    }
}

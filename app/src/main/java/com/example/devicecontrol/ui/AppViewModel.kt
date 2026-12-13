package com.example.devicecontrol.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.devicecontrol.data.AppRepository
import com.example.devicecontrol.data.BalanceData
import com.example.devicecontrol.data.DeviceItem
import com.example.devicecontrol.data.OrderHistoryItem
import com.example.devicecontrol.data.SavedDevice
import com.example.devicecontrol.data.UnlockResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class DeviceTab { Control, Me }

data class AppUiState(
    val currentTab: DeviceTab = DeviceTab.Control,
    val hasToken: Boolean = false,
    val phone: String = "",
    val code: String = "",
    val sendingCode: Boolean = false,
    val sendCodeCooldownSeconds: Int = 0,
    val loggingIn: Boolean = false,
    val loadingDevices: Boolean = false,
    val loadingBalance: Boolean = false,
    val unlocking: Boolean = false,
    val unlockingDeviceKey: String? = null,
    val devices: List<DeviceItem> = emptyList(),
    val balance: BalanceData? = null,
    val orderHistory: List<OrderHistoryItem> = emptyList(),
    val pendingUnlockDevice: DeviceItem? = null,
    val unlockStatus: String? = null,
    val orderDetail: UnlockResult? = null,
    val showOrderHistory: Boolean = false,
    val tokenDialogText: String? = null,
    val showScanner: Boolean = false,
    val scanningLookup: Boolean = false,
    val savedDeviceIds: Set<String> = emptySet(),
    val deviceDetailsMap: Map<String, SavedDevice> = emptyMap(),
    val deviceDetailDialog: SavedDevice? = null,
    val loadingDeviceDetail: Boolean = false,
    val loadingDetailDeviceKey: String? = null,
    val editingNameDevice: DeviceItem? = null,
    val pendingRemoveDevice: DeviceItem? = null,
    val toastMessage: String? = null,
    val errorMessage: String? = null,
)

class AppViewModel(
    private val repository: AppRepository,
) : ViewModel() {
    private var sendCodeCooldownJob: Job? = null
    private var serverDevices: List<DeviceItem> = emptyList()
    private val initialSaved = repository.savedDevices()
    private val initialDetails = initialSaved.associateBy { it.goodsId }
    private val _state = MutableStateFlow(
        AppUiState(
            hasToken = repository.localToken() != null,
            phone = repository.localPhone().orEmpty(),
            devices = buildMergedDevices(
                saved = initialSaved,
                remote = emptyList(),
                customNames = repository.customDeviceNames(),
                detailsMap = initialDetails,
            ),
            savedDeviceIds = initialSaved.map { it.goodsId }.toSet(),
            deviceDetailsMap = initialDetails,
            orderHistory = repository.orderHistory(),
        ),
    )
    val state: StateFlow<AppUiState> = _state

    init {
        if (repository.localToken() != null) {
            refreshDevices()
            refreshBalance()
        }
    }

    fun selectTab(tab: DeviceTab) {
        _state.update { it.copy(currentTab = tab) }
        if (tab == DeviceTab.Control && state.value.hasToken && state.value.devices.isEmpty()) {
            refreshDevices()
        }
    }

    fun updatePhone(value: String) {
        _state.update { it.copy(phone = value) }
    }

    fun updateCode(value: String) {
        _state.update { it.copy(code = value) }
    }

    fun sendCode() {
        if (state.value.sendingCode || state.value.sendCodeCooldownSeconds > 0) return
        val phone = state.value.phone.trim()
        if (phone.isBlank()) {
            showError("请输入手机号")
            return
        }
        _state.update { it.copy(sendingCode = true) }
        viewModelScope.launch {
            runCatching {
                repository.sendCode(phone)
            }.onSuccess {
                showToast("验证码已发送")
                startSendCodeCooldown()
            }.onFailure {
                showError(it.message ?: "验证码发送失败")
            }
            _state.update { it.copy(sendingCode = false) }
        }
    }

    private fun startSendCodeCooldown() {
        sendCodeCooldownJob?.cancel()
        sendCodeCooldownJob = viewModelScope.launch {
            for (remaining in SEND_CODE_COOLDOWN_SECONDS downTo 1) {
                _state.update { it.copy(sendCodeCooldownSeconds = remaining) }
                delay(1000)
            }
            _state.update { it.copy(sendCodeCooldownSeconds = 0) }
        }
    }

    fun login() = viewModelScope.launch {
        val phone = state.value.phone.trim()
        val code = state.value.code.trim()
        if (phone.isBlank() || code.isBlank()) {
            showError("请输入手机号和验证码")
            return@launch
        }
        runCatching {
            _state.update { it.copy(loggingIn = true) }
            repository.login(phone, code)
        }.onSuccess {
            _state.update { it.copy(hasToken = true, phone = phone, loggingIn = false) }
            showToast("登录成功")
            refreshBalance()
            refreshDevices()
        }.onFailure {
            _state.update { it.copy(loggingIn = false) }
            showError(it.message ?: "登录失败")
        }
    }

    fun refreshDevices() = viewModelScope.launch {
        if (!state.value.hasToken) return@launch
        runCatching {
            _state.update { it.copy(loadingDevices = true) }
            repository.latestDevices()
        }.onSuccess { devices ->
            serverDevices = devices
            val saved = repository.savedDevices()
            _state.update {
                val mergedDetails = it.deviceDetailsMap + saved.associateBy { d -> d.goodsId }
                it.copy(
                    devices = rebuildDeviceList(saved, mergedDetails),
                    savedDeviceIds = saved.map { d -> d.goodsId }.toSet(),
                    deviceDetailsMap = mergedDetails,
                    loadingDevices = false,
                )
            }
        }.onFailure {
            _state.update { it.copy(loadingDevices = false) }
            showError(it.message ?: "查询历史设备失败")
        }
    }

    fun refreshBalance() = viewModelScope.launch {
        if (!state.value.hasToken) return@launch
        runCatching {
            _state.update { it.copy(loadingBalance = true) }
            repository.queryBalance()
        }.onSuccess { balance ->
            _state.update { it.copy(balance = balance, loadingBalance = false) }
        }.onFailure {
            _state.update { it.copy(loadingBalance = false) }
            showError(it.message ?: "查询资产失败")
        }
    }

    fun requestUnlock(device: DeviceItem) {
        if (state.value.unlocking) return
        _state.update { it.copy(pendingUnlockDevice = device) }
    }

    fun dismissUnlockConfirm() {
        _state.update { it.copy(pendingUnlockDevice = null) }
    }

    fun confirmUnlock() {
        val device = state.value.pendingUnlockDevice ?: return
        _state.update { it.copy(pendingUnlockDevice = null) }
        unlock(device)
    }

    fun openScanner() {
        _state.update { it.copy(showScanner = true) }
    }

    fun closeScanner() {
        _state.update { it.copy(showScanner = false) }
    }

    fun onQrScanned(rawText: String) {
        val trimmed = rawText.trim()
        if (trimmed.isBlank() || state.value.scanningLookup || state.value.unlocking) return
        _state.update { it.copy(showScanner = false, scanningLookup = true) }
        viewModelScope.launch {
            runCatching {
                repository.addDeviceFromScan(trimmed, state.value.devices)
            }.onSuccess { saved ->
                val allSaved = repository.savedDevices()
                val deviceItem = saved.toDeviceItem()
                _state.update {
                    val mergedDetails = it.deviceDetailsMap + allSaved.associateBy { d -> d.goodsId }
                    it.copy(
                        scanningLookup = false,
                        pendingUnlockDevice = null,
                        unlocking = true,
                        unlockingDeviceKey = deviceKey(deviceItem),
                        unlockStatus = "准备解锁",
                        devices = rebuildDeviceList(allSaved, mergedDetails),
                        savedDeviceIds = allSaved.map { d -> d.goodsId }.toSet(),
                        deviceDetailsMap = mergedDetails,
                    )
                }
                showToast("已添加，正在开启：${saved.goodsName.ifBlank { saved.goodsId }}")
                performUnlock(deviceItem)
            }.onFailure { err ->
                _state.update { it.copy(scanningLookup = false) }
                showError(err.message ?: "扫码添加设备失败")
            }
        }
    }

    fun openDeviceDetails(device: DeviceItem) {
        val key = deviceKey(device)
        val existing = key?.let { state.value.deviceDetailsMap[it] }
        val customName = key?.let { repository.customDeviceNames()[it]?.takeIf(String::isNotBlank) }
        val initial = existing?.let {
            if (customName != null) it.copy(goodsName = customName) else it
        } ?: SavedDevice(
            goodsId = key.orEmpty(),
            id = device.id,
            goodsName = (customName ?: device.goodsName).ifBlank { "未命名设备" },
            originalGoodsName = device.originalGoodsName ?: device.goodsName.takeIf { it.isNotBlank() },
            categoryName = device.categoryName,
            deviceType = device.deviceType,
        )
        if (!state.value.hasToken || key.isNullOrBlank()) {
            _state.update {
                it.copy(
                    deviceDetailDialog = initial,
                    loadingDeviceDetail = false,
                    loadingDetailDeviceKey = null,
                )
            }
            return
        }
        if (state.value.loadingDeviceDetail) return
        _state.update {
            it.copy(
                loadingDeviceDetail = true,
                loadingDetailDeviceKey = key,
            )
        }
        viewModelScope.launch {
            runCatching {
                repository.fetchDeviceDetails(device, existing)
            }.onSuccess { enriched ->
                val allSaved = repository.savedDevices()
                _state.update { current ->
                    val mergedDetails = current.deviceDetailsMap + (enriched.goodsId to enriched)
                    current.copy(
                        loadingDeviceDetail = false,
                        loadingDetailDeviceKey = null,
                        deviceDetailsMap = mergedDetails,
                        devices = rebuildDeviceList(allSaved, mergedDetails),
                        deviceDetailDialog = enriched,
                    )
                }
            }.onFailure {
                _state.update { current ->
                    current.copy(
                        loadingDeviceDetail = false,
                        loadingDetailDeviceKey = null,
                        deviceDetailDialog = initial,
                    )
                }
            }
        }
    }

    fun dismissDeviceDetail() {
        _state.update {
            it.copy(
                deviceDetailDialog = null,
                loadingDeviceDetail = false,
                loadingDetailDeviceKey = null,
            )
        }
    }

    fun requestRenameDevice(device: DeviceItem) {
        if (state.value.unlocking) return
        _state.update { it.copy(editingNameDevice = device) }
    }

    fun dismissRenameDevice() {
        _state.update { it.copy(editingNameDevice = null) }
    }

    fun confirmRenameDevice(newName: String) {
        val device = state.value.editingNameDevice ?: return
        val trimmed = newName.trim()
        if (trimmed.isBlank()) {
            showError("设备名称不能为空")
            return
        }
        val key = deviceKey(device) ?: return
        repository.renameDevice(key, trimmed)
        val allSaved = repository.savedDevices()
        _state.update { current ->
            val existingDetail = current.deviceDetailsMap[key]
            val updatedDetails = if (existingDetail != null) {
                current.deviceDetailsMap + (
                    key to existingDetail.copy(
                        goodsName = trimmed,
                        originalGoodsName = existingDetail.originalGoodsName ?: existingDetail.goodsName,
                    )
                    )
            } else {
                current.deviceDetailsMap
            }
            current.copy(
                editingNameDevice = null,
                deviceDetailsMap = updatedDetails,
                devices = rebuildDeviceList(allSaved, updatedDetails),
                deviceDetailDialog = current.deviceDetailDialog?.let { dlg ->
                    if (dlg.goodsId == key) dlg.copy(goodsName = trimmed) else dlg
                },
            )
        }
        showToast("已更新设备名称")
    }

    fun requestRemoveDevice(device: DeviceItem) {
        if (state.value.unlocking) return
        _state.update { it.copy(pendingRemoveDevice = device) }
    }

    fun dismissRemoveConfirm() {
        _state.update { it.copy(pendingRemoveDevice = null) }
    }

    fun confirmRemoveDevice() {
        val device = state.value.pendingRemoveDevice ?: return
        _state.update { it.copy(pendingRemoveDevice = null) }
        val key = deviceKey(device) ?: return
        removeSavedDevice(key)
    }

    private fun removeSavedDevice(goodsId: String) {
        repository.removeSavedDevice(goodsId)
        val allSaved = repository.savedDevices()
        _state.update { current ->
            val updatedDetails = current.deviceDetailsMap - goodsId
            current.copy(
                devices = rebuildDeviceList(allSaved, updatedDetails),
                savedDeviceIds = allSaved.map { d -> d.goodsId }.toSet(),
                deviceDetailsMap = updatedDetails,
                deviceDetailDialog = if (current.deviceDetailDialog?.goodsId == goodsId) null else current.deviceDetailDialog,
            )
        }
        showToast("已移除设备")
    }

    private fun unlock(device: DeviceItem) = viewModelScope.launch {
        if (state.value.unlocking) return@launch
        _state.update {
            it.copy(
                unlocking = true,
                unlockingDeviceKey = deviceKey(device),
                unlockStatus = "准备解锁",
            )
        }
        performUnlock(device)
    }

    private suspend fun performUnlock(device: DeviceItem) {
        runCatching {
            repository.unlockDevice(device) { step ->
                _state.update { it.copy(unlockStatus = step) }
            }
        }.onSuccess { result ->
            _state.update {
                it.copy(
                    unlocking = false,
                    unlockingDeviceKey = null,
                    unlockStatus = null,
                    orderDetail = result,
                    orderHistory = repository.orderHistory(),
                )
            }
            showToast("解锁成功！订单原价：${result.originPrice}，花费小票：${result.ticketCost}")
            refreshBalance()
        }.onFailure {
            _state.update {
                it.copy(
                    unlocking = false,
                    unlockingDeviceKey = null,
                    unlockStatus = null,
                )
            }
            showError(it.message ?: "解锁失败")
        }
    }

    fun showCurrentToken() {
        val token = repository.localToken()?.takeIf { it.isNotBlank() }
        _state.update { it.copy(tokenDialogText = token ?: "当前未登录，暂无 Token") }
    }

    fun dismissCurrentToken() {
        _state.update { it.copy(tokenDialogText = null) }
    }

    fun consumeToast() {
        _state.update { it.copy(toastMessage = null) }
    }

    fun consumeError() {
        _state.update { it.copy(errorMessage = null) }
    }

    fun dismissOrderDetail() {
        _state.update { it.copy(orderDetail = null) }
    }

    fun showOrderHistory() {
        _state.update { it.copy(showOrderHistory = true, orderHistory = repository.orderHistory()) }
    }

    fun dismissOrderHistory() {
        _state.update { it.copy(showOrderHistory = false) }
    }

    fun showHistoricalOrder(item: OrderHistoryItem) {
        _state.update { it.copy(orderDetail = item.toUnlockResult(), showOrderHistory = false) }
    }

    private fun rebuildDeviceList(
        saved: List<SavedDevice>,
        detailsMap: Map<String, SavedDevice>,
    ): List<DeviceItem> = buildMergedDevices(
        saved = saved,
        remote = serverDevices,
        customNames = repository.customDeviceNames(),
        detailsMap = detailsMap,
    )

    private fun showToast(message: String) {
        _state.update { it.copy(toastMessage = message) }
    }

    private fun showError(message: String) {
        _state.update { it.copy(errorMessage = message) }
    }

    private companion object {
        const val SEND_CODE_COOLDOWN_SECONDS = 60

        fun deviceKey(device: DeviceItem): String? =
            device.goodsId?.takeIf { it.isNotBlank() } ?: device.id?.takeIf { it.isNotBlank() }

        fun buildMergedDevices(
            saved: List<SavedDevice>,
            remote: List<DeviceItem>,
            customNames: Map<String, String> = emptyMap(),
            detailsMap: Map<String, SavedDevice> = emptyMap(),
        ): List<DeviceItem> {
            val remoteByKey = remote.mapNotNull { item ->
                val key = deviceKey(item)
                if (key == null) null else key to item
            }.toMap()
            val savedKeys = saved.map { it.goodsId }.toSet()
            val savedItems = saved.map { entry ->
                val remoteItem = remoteByKey[entry.goodsId]
                val detail = detailsMap[entry.goodsId]
                val fallbackName = remoteItem?.goodsName.orEmpty()
                val rawOriginal = entry.originalGoodsName ?: fallbackName.ifBlank { entry.goodsName }
                val baseName = entry.goodsName.ifBlank { fallbackName }
                val finalName = customNames[entry.goodsId]?.takeIf { it.isNotBlank() } ?: baseName
                entry.toDeviceItem().copy(
                    goodsName = finalName,
                    originalGoodsName = rawOriginal.takeIf { it.isNotBlank() },
                    categoryName = entry.categoryName ?: detail?.categoryName ?: remoteItem?.categoryName,
                    deviceType = entry.deviceType ?: detail?.deviceType ?: remoteItem?.deviceType,
                )
            }
            val remainingRemote = remote.filter { item ->
                val key = deviceKey(item)
                key == null || key !in savedKeys
            }.map { item ->
                val key = deviceKey(item)
                val detail = key?.let { detailsMap[it] }
                val customName = key?.let { customNames[it]?.takeIf(String::isNotBlank) }
                val rawOriginal = item.originalGoodsName ?: item.goodsName.ifBlank { detail?.originalGoodsName.orEmpty() }
                item.copy(
                    goodsName = customName ?: item.goodsName,
                    originalGoodsName = rawOriginal.takeIf { it.isNotBlank() },
                    categoryName = item.categoryName ?: detail?.categoryName,
                    deviceType = item.deviceType ?: detail?.deviceType,
                )
            }
            return savedItems + remainingRemote
        }
    }
}

class AppViewModelFactory(
    private val repository: AppRepository,
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        return AppViewModel(repository) as T
    }
}

package com.example.devicecontrol.ui

import androidx.compose.ui.graphics.Color
import com.example.devicecontrol.R
import com.example.devicecontrol.data.AppRepository
import com.example.devicecontrol.data.DeviceItem
import com.example.devicecontrol.data.OrderHistoryItem
import com.example.devicecontrol.data.SavedDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceFeaturesTest {
    private val mainDispatcher = UnconfinedTestDispatcher()
    private lateinit var server: MockWebServer
    private lateinit var savedDevices: MutableList<SavedDevice>
    private lateinit var customNames: MutableMap<String, String>
    private lateinit var orderHistory: MutableList<OrderHistoryItem>
    private var detailGate: CountDownLatch? = null
    private var unlockGate: CountDownLatch? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        savedDevices = mutableListOf(
            SavedDevice(
                goodsId = "g-1",
                id = "g-1",
                goodsName = "12号楼一楼1号机3号热水",
                originalGoodsName = "12号楼一楼1号机3号热水",
                rawUrl = "https://h5.qiekj.com/skip?SN=111",
            ),
            SavedDevice(
                goodsId = "g-2",
                id = "g-2",
                goodsName = "12号楼一楼1号机直饮水",
                originalGoodsName = "12号楼一楼1号机直饮水",
            ),
        )
        customNames = mutableMapOf()
        orderHistory = mutableListOf()
        detailGate = null
        unlockGate = null

        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = when (request.path.orEmpty()) {
                    "/goods/latestUsed" -> """{"code":0,"data":[{"goodsId":"g-1","goodsName":"12号楼一楼1号机3号热水"},{"goodsId":"g-2","goodsName":"12号楼一楼1号机直饮水"}]}"""
                    "/user/balance" -> """{"code":0,"data":{"tokenCoin":"300","integral":"20","integralAmount":"0.20"}}"""
                    "/goods/normal/details" -> {
                        detailGate?.await(3, TimeUnit.SECONDS)
                        """{"code":0,"data":{"goodsName":"12号楼一楼1号机3号热水","imei":"IMEI-111","categoryName":"饮水"}}"""
                    }
                    "/goods/normal/skus" -> {
                        detailGate?.await(3, TimeUnit.SECONDS)
                        unlockGate?.await(3, TimeUnit.SECONDS)
                        """{"code":0,"data":[{"skuId":"sku-111"}]}"""
                    }
                    "/userIntegral/checkUserIsRisk" -> """{"code":0,"data":{}}"""
                    "/payChannelRoute/addUserAfterPayChannel" -> """{"code":0,"data":{}}"""
                    "/orderRisk/isCheckLocation" -> """{"code":0,"data":{}}"""
                    "/goods/water/unlock" -> """{"code":0,"data":{"orderNo":"ORD-1"}}"""
                    "/goods/water/sync" -> """{"code":0,"data":{"workStatus":3,"identify":"ORD-1"}}"""
                    "/order/afterPay/creating" -> """{"code":0,"data":{"orderId":"OID-1"}}"""
                    "/order/detail" -> """{"code":0,"data":{"tradeOrderItem":[{"originPrice":"0.20"}],"promotionList":[]}}"""
                    else -> """{"code":404,"msg":"not found"}"""
                }
                return MockResponse().setResponseCode(200).setBody(body)
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        detailGate?.countDown()
        unlockGate?.countDown()
        server.shutdown()
        Dispatchers.resetMain()
    }

    private fun createViewModel(): AppViewModel {
        val api = AppRepository.createApi(
            baseUrl = server.url("/").toString(),
            client = OkHttpClient.Builder().build(),
        )
        val repository = AppRepository(
            readTokenValue = { "test-token" },
            saveTokenValue = {},
            readPhoneValue = { "13800000000" },
            savePhoneValue = {},
            listOrderHistory = { orderHistory.toList() },
            addOrderHistory = { item -> orderHistory.add(0, item) },
            listSavedDevices = { savedDevices.toList() },
            upsertSavedDevice = { device ->
                savedDevices.removeAll { it.goodsId == device.goodsId }
                savedDevices.add(0, device)
            },
            removeSavedDeviceById = { id -> savedDevices.removeAll { it.goodsId == id } },
            api = api,
            readCustomNames = { customNames.toMap() },
            saveCustomNameValue = { goodsId, newName ->
                customNames[goodsId] = newName
                savedDevices.replaceAll { entry ->
                    if (entry.goodsId == goodsId) {
                        entry.copy(
                            goodsName = newName,
                            originalGoodsName = entry.originalGoodsName ?: entry.goodsName,
                        )
                    } else {
                        entry
                    }
                }
            },
        )
        return AppViewModel(repository)
    }

    private fun awaitCondition(
        scheduler: TestCoroutineScheduler,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            scheduler.advanceUntilIdle()
            if (condition()) return
            Thread.sleep(15)
        }
        throw AssertionError("Timed out waiting for condition")
    }

    @Test
    fun `device visual classifier maps water hot red, water cold blue, washer and shower`() {
        val hotStyle = resolveDeviceVisualStyle(DeviceItem(goodsId = "1", goodsName = "12号楼一楼1号机3号热水"))
        assertEquals(DeviceVisualKind.WATER_HOT, hotStyle.kind)
        assertEquals(R.drawable.ic_device_water_dispenser, hotStyle.iconRes)
        assertEquals(Color(0xFFD32F2F), hotStyle.iconTint)

        val coldStyle = resolveDeviceVisualStyle(DeviceItem(goodsId = "2", goodsName = "12号楼一楼直饮水"))
        assertEquals(DeviceVisualKind.WATER_COLD, coldStyle.kind)
        assertEquals(R.drawable.ic_device_water_dispenser, coldStyle.iconRes)
        assertEquals(Color(0xFF1976D2), coldStyle.iconTint)

        val washerStyle = resolveDeviceVisualStyle(DeviceItem(goodsId = "3", goodsName = "3号楼滚筒洗衣机"))
        assertEquals(DeviceVisualKind.WASHER, washerStyle.kind)
        assertEquals(R.drawable.ic_device_washer, washerStyle.iconRes)

        val showerStyle = resolveDeviceVisualStyle(DeviceItem(goodsId = "4", goodsName = "男寝淋浴间"))
        assertEquals(DeviceVisualKind.SHOWER, showerStyle.kind)
        assertEquals(R.drawable.ic_device_shower, showerStyle.iconRes)

        val renamedHotStyle = resolveDeviceVisualStyle(
            DeviceItem(
                goodsId = "5",
                goodsName = "常用机器A",
                originalGoodsName = "12号楼一楼1号机3号热水",
            ),
        )
        assertEquals(DeviceVisualKind.WATER_HOT, renamedHotStyle.kind)
        assertEquals(Color(0xFFD32F2F), renamedHotStyle.iconTint)
    }

    @Test
    fun `openDeviceDetails waits for network enrichment before showing dialog`() = runTest(mainDispatcher) {
        val vm = createViewModel()
        awaitCondition(testScheduler) { !vm.state.value.loadingDevices && !vm.state.value.loadingBalance }

        val gate = CountDownLatch(1)
        detailGate = gate

        vm.openDeviceDetails(vm.state.value.devices.first { it.goodsId == "g-1" })
        testScheduler.advanceUntilIdle()

        // Dialog must remain closed until full details finish loading (no flicker).
        assertTrue(vm.state.value.loadingDeviceDetail)
        assertEquals("g-1", vm.state.value.loadingDetailDeviceKey)
        assertNull(vm.state.value.deviceDetailDialog)

        gate.countDown()
        awaitCondition(testScheduler) { !vm.state.value.loadingDeviceDetail && vm.state.value.deviceDetailDialog != null }

        val shown = vm.state.value.deviceDetailDialog
        assertNotNull(shown)
        assertEquals("IMEI-111", shown?.imei)
        assertEquals(listOf("sku-111"), shown?.skuIds)
        assertEquals("饮水", shown?.categoryName)
    }

    @Test
    fun `unlocking tracks unlockingDeviceKey while active and clears on completion`() = runTest(mainDispatcher) {
        val vm = createViewModel()
        awaitCondition(testScheduler) { !vm.state.value.loadingDevices && !vm.state.value.loadingBalance }

        val gate = CountDownLatch(1)
        unlockGate = gate

        val firstDevice = vm.state.value.devices.first { it.goodsId == "g-1" }
        vm.requestUnlock(firstDevice)
        vm.confirmUnlock()
        testScheduler.advanceUntilIdle()

        assertTrue(vm.state.value.unlocking)
        assertEquals("g-1", vm.state.value.unlockingDeviceKey)

        gate.countDown()
        awaitCondition(testScheduler) { !vm.state.value.unlocking }

        assertNull(vm.state.value.unlockingDeviceKey)
        assertEquals("ORD-1", vm.state.value.orderDetail?.orderNo)
    }

    @Test
    fun `renameDevice persists custom name across refreshes and keeps original category`() = runTest(mainDispatcher) {
        val vm = createViewModel()
        awaitCondition(testScheduler) { !vm.state.value.loadingDevices && !vm.state.value.loadingBalance }

        val target = vm.state.value.devices.first { it.goodsId == "g-1" }
        vm.requestRenameDevice(target)
        assertNotNull(vm.state.value.editingNameDevice)

        vm.confirmRenameDevice("   ")
        assertEquals("设备名称不能为空", vm.state.value.errorMessage)
        assertNotNull(vm.state.value.editingNameDevice)
        vm.consumeError()

        vm.confirmRenameDevice("宿舍热水1号")
        assertNull(vm.state.value.editingNameDevice)
        assertEquals("宿舍热水1号", vm.state.value.devices.first { it.goodsId == "g-1" }.goodsName)
        assertEquals("12号楼一楼1号机3号热水", vm.state.value.devices.first { it.goodsId == "g-1" }.originalGoodsName)

        // Refreshing from server should retain user custom name.
        vm.refreshDevices()
        awaitCondition(testScheduler) { !vm.state.value.loadingDevices }
        val refreshed = vm.state.value.devices.first { it.goodsId == "g-1" }
        assertEquals("宿舍热水1号", refreshed.goodsName)
        assertEquals(DeviceVisualKind.WATER_HOT, resolveDeviceVisualStyle(refreshed).kind)
    }
}

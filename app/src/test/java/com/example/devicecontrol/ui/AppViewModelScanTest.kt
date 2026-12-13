package com.example.devicecontrol.ui

import com.example.devicecontrol.data.AppRepository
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
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalCoroutinesApi::class)
class AppViewModelScanTest {
    private val mainDispatcher = UnconfinedTestDispatcher()
    private lateinit var server: MockWebServer
    private lateinit var recordedPaths: CopyOnWriteArrayList<String>
    private lateinit var savedDevices: MutableList<SavedDevice>
    private lateinit var orderHistory: MutableList<OrderHistoryItem>
    private var scanShouldFail = false

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
        recordedPaths = CopyOnWriteArrayList()
        savedDevices = mutableListOf()
        orderHistory = mutableListOf()
        scanShouldFail = false

        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                recordedPaths += path
                val body = when (path) {
                    "/goods/latestUsed" -> """{"code":0,"data":[]}"""
                    "/user/balance" -> """{"code":0,"data":{"tokenCoin":"500","integral":"10","integralAmount":"0.10"}}"""
                    "/goods/scan/v2" -> if (scanShouldFail) {
                        """{"code":500,"msg":"无效的设备二维码","data":{}}"""
                    } else {
                        """{"code":0,"data":{"goodsId":"g-99","id":"id-99","goodsName":"12号楼一楼2号热水"}}"""
                    }
                    "/goods/normal/details" -> """{"code":0,"data":{"goodsName":"12号楼一楼2号热水","imei":"IMEI-99"}}"""
                    "/goods/normal/skus" -> """{"code":0,"data":[{"skuId":"sku-99"}]}"""
                    "/userIntegral/checkUserIsRisk" -> """{"code":0,"data":{}}"""
                    "/payChannelRoute/addUserAfterPayChannel" -> """{"code":0,"data":{}}"""
                    "/orderRisk/isCheckLocation" -> """{"code":0,"data":{}}"""
                    "/goods/water/unlock" -> """{"code":0,"data":{"msgId":"m-1","orderNo":"ORD-99"}}"""
                    "/goods/water/sync" -> """{"code":0,"data":{"workStatus":3,"identify":"ORD-99"}}"""
                    "/order/afterPay/creating" -> """{"code":0,"data":{"orderId":"OID-99"}}"""
                    "/order/detail" -> """{"code":0,"data":{"tradeOrderItem":[{"originPrice":"0.30"}],"promotionList":[{"promotionType":4,"discountAmount":"0.30"}]}}"""
                    else -> """{"code":404,"msg":"not found"}"""
                }
                return MockResponse().setResponseCode(200).setBody(body)
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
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
            addOrderHistory = { item ->
                orderHistory.removeAll { it.orderNo == item.orderNo }
                orderHistory.add(0, item)
            },
            listSavedDevices = { savedDevices.toList() },
            upsertSavedDevice = { device ->
                savedDevices.removeAll { it.goodsId == device.goodsId }
                savedDevices.add(0, device)
            },
            removeSavedDeviceById = { id ->
                savedDevices.removeAll { it.goodsId == id }
            },
            api = api,
        )
        return AppViewModel(repository)
    }

    private fun awaitDone(vm: AppViewModel, scheduler: TestCoroutineScheduler) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            scheduler.advanceUntilIdle()
            val s = vm.state.value
            if (!s.scanningLookup && !s.unlocking && !s.loadingDevices && !s.loadingBalance) {
                return
            }
            Thread.sleep(15)
        }
        throw AssertionError("Timed out waiting for ViewModel idle: ${vm.state.value}")
    }

    @Test
    fun `onQrScanned adds device to list and immediately unlocks without confirm dialog`() = runTest(mainDispatcher) {
        val vm = createViewModel()
        awaitDone(vm, testScheduler)
        recordedPaths.clear()

        vm.openScanner()
        assertTrue(vm.state.value.showScanner)

        vm.onQrScanned("TEST_QR_99")
        awaitDone(vm, testScheduler)

        val state = vm.state.value
        assertFalse(state.showScanner)
        assertFalse(state.scanningLookup)
        assertFalse(state.unlocking)
        assertNull(state.pendingUnlockDevice)
        assertNull(state.errorMessage)

        assertTrue(state.devices.any { it.goodsId == "g-99" && it.goodsName == "12号楼一楼2号热水" })
        assertTrue("g-99" in state.savedDeviceIds)
        assertNotNull(state.orderDetail)
        assertEquals("ORD-99", state.orderDetail?.orderNo)
        assertEquals("OID-99", state.orderDetail?.orderId)
        assertTrue(recordedPaths.contains("/goods/scan/v2"))
        assertTrue(recordedPaths.contains("/goods/water/unlock"))
        assertTrue(recordedPaths.contains("/order/detail"))
    }

    @Test
    fun `onQrScanned stops before unlock when scan resolution fails`() = runTest(mainDispatcher) {
        scanShouldFail = true
        val vm = createViewModel()
        awaitDone(vm, testScheduler)
        recordedPaths.clear()

        vm.onQrScanned("BAD_QR")
        awaitDone(vm, testScheduler)

        val state = vm.state.value
        assertFalse(state.scanningLookup)
        assertFalse(state.unlocking)
        assertNull(state.orderDetail)
        assertEquals("无效的设备二维码", state.errorMessage)
        assertFalse(recordedPaths.contains("/goods/water/unlock"))
    }
}

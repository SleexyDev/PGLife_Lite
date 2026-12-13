package com.example.devicecontrol.data

import com.squareup.moshi.Types
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ApiResponseParsingTest {
    private lateinit var server: MockWebServer
    private lateinit var repository: AppRepository

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        val api = AppRepository.createApi(
            baseUrl = server.url("/").toString(),
            client = OkHttpClient.Builder().build(),
        )
        repository = AppRepository(
            readTokenValue = { "test-token" },
            saveTokenValue = {},
            readPhoneValue = { "13800000000" },
            savePhoneValue = {},
            listOrderHistory = { emptyList() },
            addOrderHistory = {},
            listSavedDevices = { emptyList() },
            upsertSavedDevice = {},
            removeSavedDeviceById = {},
            api = api,
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `latestDevices surfaces server error message when failed response has object data before code`() = runTest {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"data":{},"code":401,"msg":"登录已过期"}"""),
        )

        val error = runCatching { repository.latestDevices() }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals("登录已过期", error?.message)
    }

    @Test
    fun `latestDevices returns empty list when success response returns empty object or null or blank string`() = runTest {
        server.enqueue(MockResponse().setBody("""{"code":0,"msg":"成功","data":{}}"""))
        assertEquals(emptyList<DeviceItem>(), repository.latestDevices())

        server.enqueue(MockResponse().setBody("""{"code":0,"msg":"成功","data":null}"""))
        assertEquals(emptyList<DeviceItem>(), repository.latestDevices())

        server.enqueue(MockResponse().setBody("""{"code":200,"data":""}"""))
        assertEquals(emptyList<DeviceItem>(), repository.latestDevices())
    }

    @Test
    fun `latestDevices unwraps paginated object and preserves integer ids as exact strings`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"code":0,"data":{"tags":["unused"],"total":1,"rows":[{"goodsId":1001,"goodsName":"12号楼一楼1号机3号热水","id":2002}]}}""",
            ),
        )

        val devices = repository.latestDevices()
        assertEquals(1, devices.size)
        assertEquals("1001", devices[0].goodsId)
        assertEquals("2002", devices[0].id)
        assertEquals("12号楼一楼1号机3号热水", devices[0].goodsName)
    }

    @Test
    fun `latestDevices unwraps single custom array field inside object`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"code":"0","data":{"customDevices":[{"goodsId":"g1","goodsName":"热水机"}]}}""",
            ),
        )

        val devices = repository.latestDevices()
        assertEquals(listOf(DeviceItem(goodsId = "g1", goodsName = "热水机")), devices)
    }

    @Test
    fun `unlockDevice surfaces business message when sku response fails with object data`() = runTest {
        server.enqueue(
            MockResponse().setBody("""{"code":500,"message":"设备离线，请稍后再试","data":{}}"""),
        )

        val error = runCatching {
            repository.unlockDevice(DeviceItem(goodsId = "123", goodsName = "热水机")) {}
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals("设备离线，请稍后再试", error?.message)
    }

    @Test
    fun `queryBalance throws business message even if failed response has object data`() = runTest {
        server.enqueue(
            MockResponse().setBody("""{"code":401,"msg":"token失效","data":{}}"""),
        )

        val error = runCatching { repository.queryBalance() }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals("token失效", error?.message)
    }

    @Test
    fun `queryBalance skips unexpected array data on success and reports missing data`() = runTest {
        server.enqueue(
            MockResponse().setBody("""{"code":0,"msg":"成功","data":[]}"""),
        )

        val error = runCatching { repository.queryBalance() }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertEquals("接口未返回 data", error?.message)
    }

    @Test
    fun `envelope adapter round trips list payload via moshi`() {
        val moshi = AppRepository.createMoshi()
        val type = Types.newParameterizedType(
            ApiEnvelope::class.java,
            Types.newParameterizedType(List::class.java, DeviceItem::class.java),
        )
        val adapter = moshi.adapter<ApiEnvelope<List<DeviceItem>>>(type)
        val original = ApiEnvelope(
            code = 0,
            msg = "ok",
            data = listOf(DeviceItem(goodsId = "42", goodsName = "1号热水", id = "42")),
        )

        val json = adapter.toJson(original)
        val decoded = adapter.fromJson(json)
        assertEquals(original, decoded)
    }

    @Test
    fun `lenient list rejects non-blank arbitrary string`() {
        val moshi = AppRepository.createMoshi()
        val type = Types.newParameterizedType(List::class.java, DeviceItem::class.java)
        val adapter = moshi.adapter<List<DeviceItem>>(type)

        assertThrows(Exception::class.java) {
            adapter.fromJson(""""not-an-array"""")
        }
    }
}

package maestro.drivers

import CdpTarget
import CdpClient
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.coEvery
import maestro.DeviceUnreachableException
import maestro.MaestroException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.openqa.selenium.InvalidArgumentException
import org.openqa.selenium.TimeoutException
import org.openqa.selenium.WebDriver
import org.openqa.selenium.WebDriverException
import org.openqa.selenium.NoSuchSessionException
import org.openqa.selenium.NoSuchWindowException
import org.openqa.selenium.chrome.ChromeDriverService
import java.time.Duration
import java.io.IOException

class CdpWebDriverTest {

    // JS 실패를 null로 바꿔 실제 연결 오류가 Int 변환 오류로 가려지지 않게 한다.
    @Test
    fun `deviceInfo preserves a dead CDP connection as connection error`() {
        val selenium = mockk<WebDriver>()
        every { selenium.windowHandle } returns "window"
        every { selenium.windowHandles } returns setOf("window")
        val cdp = mockk<CdpClient>()
        coEvery { cdp.listTargets() } throws IOException("Connection refused")
        val driver = makeDriver().apply { seleniumDriver = selenium }
        CdpWebDriver::class.java.getDeclaredField("cdpClient").apply { isAccessible = true }.set(driver, cdp)
        val error = assertThrows<DeviceUnreachableException> { driver.deviceInfo() }
        assertThat(error.cause).isInstanceOf(IOException::class.java)
    }

    // 브라우저를 닫을 때 HTTP 엔진도 정리해 세션 교체마다 소켓이 쌓이지 않게 한다.
    @Test
    fun `close releases CDP client even when quit fails`() {
        val selenium = mockk<WebDriver>()
        every { selenium.quit() } throws NoSuchSessionException("already disconnected")
        val cdp = mockk<CdpClient>(relaxed = true)
        val driver = makeDriver().apply { seleniumDriver = selenium }
        CdpWebDriver::class.java.getDeclaredField("cdpClient").apply { isAccessible = true }.set(driver, cdp)
        driver.close()
        verify(exactly = 1) { cdp.close() }
    }

    // 닫힌 창 오류를 연결 오류로 분류해 MCP가 새 웹 세션을 만들 수 있게 한다.
    @Test
    fun `closed window is a device connection failure`() {
        val selenium = mockk<WebDriver>()
        every { selenium.windowHandle } throws NoSuchWindowException("target window already closed")
        val driver = makeDriver().apply { seleniumDriver = selenium }
        val error = assertThrows<DeviceUnreachableException> { driver.checkConnection() }
        assertThat(error.cause).isInstanceOf(NoSuchWindowException::class.java)
    }

    // ChromeDriver가 종료된 경우도 일반 화면 검증 실패와 구분한다.
    @Test
    fun `invalid session is a device connection failure`() {
        val selenium = mockk<WebDriver>()
        every { selenium.windowHandle } throws NoSuchSessionException("invalid session id")
        val driver = makeDriver().apply { seleniumDriver = selenium }
        assertThrows<DeviceUnreachableException> { driver.checkConnection() }
    }

    // 정상 창을 확인하는 동안 페이지 이동이나 종료를 일으키지 않는다.
    @Test
    fun `live session check only reads window handles`() {
        val selenium = mockk<WebDriver>()
        every { selenium.windowHandle } returns "window"
        every { selenium.windowHandles } returns setOf("window")
        val driver = makeDriver().apply { seleniumDriver = selenium }
        driver.checkConnection()
        verify(exactly = 0) { selenium.quit() }
        verify(exactly = 0) { selenium.get(any()) }
    }

    // 끊긴 세션의 quit이 실패해도 ChromeDriver 서비스 정리와 필드 초기화를 수행한다.
    @Test
    fun `quit failure still stops owned driver service`() {
        val selenium = mockk<WebDriver>()
        every { selenium.quit() } throws NoSuchSessionException("already disconnected")
        val service = mockk<ChromeDriverService>(relaxed = true)
        val driver = makeDriver().apply { seleniumDriver = selenium; chromeDriverService = service }
        driver.close()
        verify(exactly = 1) { service.stop() }
        assertThat(driver.seleniumDriver).isNull()
        assertThat(driver.chromeDriverService).isNull()
    }

    private fun makeDriver() = CdpWebDriver(isStudio = false, isHeadless = false, screenSize = null)

    private fun target(id: String, type: String, url: String) =
        CdpTarget(id = id, title = id, url = url, type = type, webSocketDebuggerUrl = "ws://$id")

    // Web state selectors must distinguish enabled, disabled, and missing states.
    @Test
    fun `DOM enabled state reaches TreeNode for parents and children`() {
        val driver = makeDriver()
        for (enabled in listOf(true, false, null)) {
            val attributes = mutableMapOf<String, Any>("text" to "Submit", "bounds" to "[0,0][100,20]")
            if (enabled != null) attributes["enabled"] = enabled
            val child = mapOf("attributes" to attributes, "children" to emptyList<Any>())
            val node = driver.parseDomAsTreeNodes(mapOf("attributes" to attributes, "children" to listOf(child)))
            assertThat(node.enabled).isEqualTo(enabled)
            assertThat(node.children.single().enabled).isEqualTo(enabled)
        }
    }

    @Test
    fun `selectTarget prefers the window Selenium holds`() {
        val targets = listOf(
            target("popup", "browser_ui", "chrome://omnibox-popup.top-chrome/"),
            target("other-tab", "page", "https://example.com/"),
            target("under-test", "page", "https://www.saucedemo.com/"),
        )

        val selected = makeDriver().selectTarget(targets, windowHandle = "under-test")

        assertThat(selected?.id).isEqualTo("under-test")
    }

    @Test
    fun `selectTarget skips browser and extension targets when the handle is unknown`() {
        // Chrome 151 lists its omnibox WebUI first, and a profile with extensions adds more ahead
        // of the page. Evaluating against any of them reads the wrong DOM.
        val targets = listOf(
            target("worker", "service_worker", "chrome-extension://abc/service_worker.js"),
            target("popup", "browser_ui", "chrome://omnibox-popup.top-chrome/"),
            target("frame", "iframe", "chrome-untrusted://new-tab-page/one-google-bar"),
            target("under-test", "page", "https://www.saucedemo.com/"),
        )

        val selected = makeDriver().selectTarget(targets, windowHandle = null)

        assertThat(selected?.id).isEqualTo("under-test")
    }

    @Test
    fun `selectTarget falls back to an internal page when that is all there is`() {
        val targets = listOf(
            target("popup", "browser_ui", "chrome://omnibox-popup.top-chrome/"),
            target("newtab", "page", "chrome://newtab/"),
        )

        val selected = makeDriver().selectTarget(targets, windowHandle = null)

        assertThat(selected?.id).isEqualTo("newtab")
    }

    @Test
    fun `selectTarget returns null when no page target exists`() {
        val targets = listOf(target("popup", "browser_ui", "chrome://omnibox-popup.top-chrome/"))

        assertThat(makeDriver().selectTarget(targets, windowHandle = null)).isNull()
    }

    @Test
    fun `parseDomAsTreeNodes handles bounds as String`() {
        val dom = mapOf(
            "attributes" to mapOf("text" to "Button", "bounds" to "[10,20][110,60]"),
            "children" to emptyList<Any>(),
        )
        val node = makeDriver().parseDomAsTreeNodes(dom)
        assertThat(node.attributes["bounds"]).isEqualTo("[10,20][110,60]")
    }

    @Test
    fun `parseDomAsTreeNodes handles bounds as LinkedHashMap`() {
        val dom = mapOf(
            "attributes" to mapOf(
                "text" to "Button",
                "bounds" to mapOf("left" to 10, "top" to 20, "right" to 110, "bottom" to 60),
            ),
            "children" to emptyList<Any>(),
        )
        val node = makeDriver().parseDomAsTreeNodes(dom)
        assertThat(node.attributes["bounds"]).isEqualTo("[10,20][110,60]")
    }

    @Test
    fun `parseDomAsTreeNodes uses fallback for unknown bounds type`() {
        val dom = mapOf(
            "attributes" to mapOf("text" to "Button", "bounds" to 42L),
            "children" to emptyList<Any>(),
        )
        val node = makeDriver().parseDomAsTreeNodes(dom)
        assertThat(node.attributes["bounds"]).isEqualTo("[0,0][0,0]")
    }

    private fun driverWhoseNavigationThrows(error: WebDriverException): CdpWebDriver {
        val timeouts = mockk<WebDriver.Timeouts>()
        every { timeouts.pageLoadTimeout } returns Duration.ofSeconds(300)
        every { timeouts.pageLoadTimeout(any()) } returns timeouts

        val options = mockk<WebDriver.Options>()
        every { options.timeouts() } returns timeouts

        val selenium = mockk<WebDriver>()
        every { selenium.manage() } returns options
        every { selenium.get(any()) } throws error

        return makeDriver().apply { seleniumDriver = selenium }
    }

    @Test
    fun `launchApp fails with a MaestroException when the page cannot be opened`() {
        val driver = driverWhoseNavigationThrows(
            WebDriverException("unknown error: net::ERR_CONNECTION_REFUSED\n  (Session info: chrome=147.0)")
        )

        val error = assertThrows<MaestroException.UnableToLaunchApp> {
            driver.launchApp("http://127.0.0.1:1/", emptyMap())
        }

        assertThat(error.message)
            .isEqualTo("Unable to open http://127.0.0.1:1/: unknown error: net::ERR_CONNECTION_REFUSED")
    }

    @Test
    fun `launchApp launches nothing for an app id that is not a URL`() {
        val driver = driverWhoseNavigationThrows(InvalidArgumentException("invalid argument"))

        driver.launchApp("com.example.app", emptyMap())
    }

    @Test
    fun `launchApp continues when the page is still loading at the timeout`() {
        val driver = driverWhoseNavigationThrows(TimeoutException("timeout: Timed out receiving message from renderer"))

        driver.launchApp("https://example.com", emptyMap())
    }
}

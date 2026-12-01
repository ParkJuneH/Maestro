package maestro.cli.mcp

import device.SimctlIOSDevice
import ios.xctest.XCTestIOSDevice
import maestro.Maestro
import maestro.DeviceConnectionException
import kotlinx.coroutines.runBlocking
import maestro.cli.CliError
import maestro.cli.mcp.viewer.McpViewerDriver
import maestro.cli.mcp.viewer.McpViewerEvents
import maestro.cli.mcp.viewer.StreamDeviceType
import maestro.cli.mcp.viewer.ViewerEvent
import maestro.cli.report.TestDebugReporter
import maestro.android.AndroidDeviceConnection
import maestro.device.DeviceService
import maestro.device.Device
import maestro.device.Platform
import maestro.drivers.AndroidDriver
import maestro.drivers.CdpWebDriver
import maestro.drivers.IOSDriver
import maestro.utils.CliInsights
import maestro.utils.TempFileHandler
import util.IOSDeviceType
import util.XCRunnerCLIUtils
import xcuitest.XCTestClient
import xcuitest.XCTestDriverClient
import xcuitest.installer.Context
import xcuitest.installer.LocalXCTestInstaller
import xcuitest.installer.LocalXCTestInstaller.IOSDriverConfig
import java.util.concurrent.ConcurrentHashMap

internal class McpMaestroSessionManager(
    private val sessionFactory: ((String) -> McpMaestroSession)? = null,
) : AutoCloseable {
    private val sessions = ConcurrentHashMap<String, McpMaestroSession>()

    fun <T> withSession(
        deviceId: String,
        block: (McpMaestroSession) -> T,
    ): T {
        var session = sessions.computeIfAbsent(deviceId) {
            newSession(deviceId)
        }
        // iOS 연결이 한 번 끊기면 클라이언트가 오류를 유지하므로 작업 전에 세션을 교체한다.
        // 화면 조작이나 flow 자체는 재실행하지 않아 중복 제출을 피한다.
        if (session.platform == "ios" || session.platform == "web") {
            try {
                if (session.platform == "web") session.checkConnection?.invoke()
                else runBlocking { session.maestro.deviceInfo() }
            } catch (e: DeviceConnectionException) {
                discardSession(deviceId, session)
                session = sessions.computeIfAbsent(deviceId) { newSession(deviceId) }
            }
        }
        return try {
            block(session)
        } catch (e: DeviceConnectionException) {
            // 실행 중 연결이 끊기면 결과는 호출자에게 돌려주고 다음 호출에서 새로 연결한다.
            discardSession(deviceId, session)
            throw e
        }
    }

    // 새 세션을 만들고 Viewer에도 새 연결을 알린다.
    private fun newSession(deviceId: String): McpMaestroSession =
        (sessionFactory?.invoke(deviceId) ?: createSession(deviceId)).also { publishConnected(it) }

    // 해당 기기의 실패한 세션만 제거하고 정리 오류가 원래 연결 오류를 가리지 않게 한다.
    private fun discardSession(deviceId: String, session: McpMaestroSession) {
        if (sessions.remove(deviceId, session)) {
            runCatching { session.close() }
        }
    }

    private fun publishConnected(session: McpMaestroSession) {
        McpViewerEvents.publish(
            ViewerEvent.MaestroConnected(
                platform = session.platform,
                deviceType = session.streamDeviceType,
                deviceId = session.deviceId,
            )
        )
    }

    override fun close() {
        sessions.values.forEach { session ->
            runCatching { session.close() }
        }
        sessions.clear()
    }

    private fun createSession(deviceId: String): McpMaestroSession {
        if (deviceId == WEB_DEVICE_ID) {
            return createWebSession()
        }

        val device = DeviceService.listConnectedDevices()
            .find { it.instanceId.equals(deviceId, ignoreCase = true) }
            ?: throw CliError("Device with id $deviceId is not connected")
        val streamDeviceType = StreamDeviceType.forConnected(device)
            ?: throw UnsupportedOperationException(
                "Device ${device.instanceId} (${device.platform}/${device.deviceType}) is not supported by the MCP server"
            )

        return when (device.platform) {
            Platform.ANDROID -> createAndroidSession(device, streamDeviceType)
            Platform.IOS -> createIosSession(device, streamDeviceType)
            Platform.WEB -> createWebSession()
        }
    }

    private fun createAndroidSession(device: Device.Connected, streamDeviceType: StreamDeviceType): McpMaestroSession {
        val connection = AndroidDeviceConnection.byId(device.instanceId)
            ?: error("Unable to find device with id ${device.instanceId}")
        val driver = McpViewerDriver(AndroidDriver(connection, device.instanceId, true), "android")
        return McpMaestroSession(
            maestro = Maestro.android(driver),
            platform = "android",
            streamDeviceType = streamDeviceType,
            deviceId = device.instanceId,
        )
    }

    private fun createIosSession(device: Device.Connected, streamDeviceType: StreamDeviceType): McpMaestroSession {
        val driver = McpViewerDriver(createIOSDriver(device.instanceId, device.deviceType), "ios")
        return McpMaestroSession(
            maestro = Maestro.ios(driver, openDriver = true),
            platform = "ios",
            streamDeviceType = streamDeviceType,
            deviceId = device.instanceId,
        )
    }

    private fun createWebSession(): McpMaestroSession {
        val webDriver = CdpWebDriver(isStudio = false, isHeadless = false, screenSize = null)
        val driver = McpViewerDriver(webDriver, "web")
        driver.open()
        return McpMaestroSession(
            maestro = Maestro(driver),
            platform = "web",
            streamDeviceType = null,
            deviceId = WEB_DEVICE_ID,
            checkConnection = webDriver::checkConnection,
        )
    }

    private fun createIOSDriver(
        deviceId: String,
        deviceType: Device.DeviceType,
    ): IOSDriver {
        require(deviceType == Device.DeviceType.SIMULATOR) {
            "Unsupported device type $deviceType for iOS platform"
        }

        val iOSDriverConfig = IOSDriverConfig(
            prebuiltRunner = false,
            sourceDirectory = "driver-iPhoneSimulator",
            context = Context.CLI,
            snapshotKeyHonorModalViews = null,
        )

        val tempFileHandler = TempFileHandler()
        val deviceController = SimctlIOSDevice(
            deviceId = deviceId,
            tempFileHandler = tempFileHandler,
        )

        val xcTestInstaller = LocalXCTestInstaller(
            deviceId = deviceId,
            host = DEFAULT_XCTEST_HOST,
            defaultPort = DEFAULT_XCTEST_PORT,
            reinstallDriver = true,
            deviceType = IOSDeviceType.SIMULATOR,
            iOSDriverConfig = iOSDriverConfig,
            deviceController = deviceController,
            tempFileHandler = tempFileHandler,
            logsDir = TestDebugReporter.getDebugOutputPath().toFile(),
        )

        val xcTestDevice = XCTestIOSDevice(
            deviceId = deviceId,
            client = XCTestDriverClient(
                installer = xcTestInstaller,
                client = XCTestClient(DEFAULT_XCTEST_HOST, DEFAULT_XCTEST_PORT),
                reinstallDriver = true,
            ),
            getInstalledApps = { XCRunnerCLIUtils(tempFileHandler).listApps(deviceId) },
        )

        return IOSDriver(
            iosDevice = ios.LocalIOSDevice(
                deviceId = deviceId,
                xcTestDevice = xcTestDevice,
                deviceController = deviceController,
                insights = CliInsights,
            ),
            insights = CliInsights,
        )
    }

    data class McpMaestroSession(
        val maestro: Maestro,
        val platform: String,
        // null for web sessions, which the viewer doesn't stream.
        val streamDeviceType: StreamDeviceType?,
        val deviceId: String,
        val checkConnection: (() -> Unit)? = null,
    ) {
        fun close() {
            maestro.close()
        }
    }

    private companion object {
        private const val DEFAULT_XCTEST_HOST = "127.0.0.1"
        private const val DEFAULT_XCTEST_PORT = 22087
        private const val WEB_DEVICE_ID = "chromium"
    }
}

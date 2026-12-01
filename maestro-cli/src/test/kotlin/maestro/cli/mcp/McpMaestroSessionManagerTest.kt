package maestro.cli.mcp

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import maestro.DeviceUnreachableException
import maestro.Maestro
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.IOException

class McpMaestroSessionManagerTest {
    // 브라우저를 닫아도 다음 도구 호출에서 같은 Selenium 세션을 반복 사용하지 않는다.
    @Test
    fun `closed web session is replaced before executing the operation`() {
        val dead = session().copy(platform = "web", checkConnection = { throw unreachable() })
        val fresh = session().copy(platform = "web", checkConnection = {})
        val created = ArrayDeque(listOf(dead, fresh))
        val manager = McpMaestroSessionManager { created.removeFirst() }
        var executions = 0
        manager.withSession("chromium") { executions++; assertThat(it).isSameInstanceAs(fresh) }
        assertThat(executions).isEqualTo(1)
        verify(exactly = 1) { dead.maestro.close() }
        manager.withSession("chromium") { assertThat(it).isSameInstanceAs(fresh) }
        assertThat(created).isEmpty()
    }

    // 웹 연결을 교체할 때 같은 MCP의 모바일 연결까지 닫히지 않게 한다.
    @Test
    fun `replacing a web session preserves the iOS session`() {
        val ios = session()
        val dead = session().copy(platform = "web", checkConnection = { throw unreachable() })
        val fresh = session().copy(platform = "web", checkConnection = {})
        val web = ArrayDeque(listOf(dead, fresh))
        val manager = McpMaestroSessionManager { if (it == "ios") ios else web.removeFirst() }
        manager.withSession("ios") {}
        manager.withSession("chromium") { assertThat(it).isSameInstanceAs(fresh) }
        manager.withSession("ios") { assertThat(it).isSameInstanceAs(ios) }
        verify(exactly = 0) { ios.maestro.close() }
    }

    // 웹 저장 중 연결이 끊겨도 저장 작업을 자동으로 다시 실행하지 않는다.
    @Test
    fun `web operation failure is not replayed`() {
        val old = session().copy(platform = "web", checkConnection = {})
        val manager = McpMaestroSessionManager { old }
        var executions = 0
        assertThrows(DeviceUnreachableException::class.java) {
            manager.withSession("chromium") { executions++; throw unreachable() }
        }
        assertThat(executions).isEqualTo(1)
        verify(exactly = 1) { old.maestro.close() }
    }

    // 시뮬레이터 재부팅 후 죽은 클라이언트를 재사용해 모든 도구가 계속 실패하는 회귀를 막는다.
    @Test
    fun `dead iOS preflight is replaced before executing the operation`() {
        val dead = session()
        val fresh = session()
        coEvery { dead.maestro.deviceInfo() } throws unreachable()
        val created = ArrayDeque(listOf(dead, fresh))
        val manager = McpMaestroSessionManager { created.removeFirst() }
        var executions = 0

        val result = manager.withSession("ios") {
            executions++
            assertThat(it).isSameInstanceAs(fresh)
            "connected"
        }

        assertThat(result).isEqualTo("connected")
        assertThat(executions).isEqualTo(1)
        verify(exactly = 1) { dead.maestro.close() }
        manager.withSession("ios") { assertThat(it).isSameInstanceAs(fresh) }
        assertThat(created).isEmpty()
    }

    // 전송 실패 뒤 제출 명령을 자동 재실행해 중복 데이터를 만드는 일을 막는다.
    @Test
    fun `operation connection failure is evicted without replay`() {
        val old = session()
        val fresh = session()
        val created = ArrayDeque(listOf(old, fresh))
        val manager = McpMaestroSessionManager { created.removeFirst() }
        var executions = 0

        assertThrows(DeviceUnreachableException::class.java) {
            manager.withSession("ios") {
                executions++
                throw unreachable()
            }
        }

        assertThat(executions).isEqualTo(1)
        verify(exactly = 1) { old.maestro.close() }
        manager.withSession("ios") { assertThat(it).isSameInstanceAs(fresh) }
    }

    // 단언 실패를 연결 오류로 취급해 세션과 앱 상태를 불필요하게 바꾸지 않는다.
    @Test
    fun `ordinary test failures preserve the session`() {
        val current = session()
        var creations = 0
        val manager = McpMaestroSessionManager { creations++; current }
        assertThrows(IllegalStateException::class.java) {
            manager.withSession("ios") { error("Assertion failed") }
        }
        manager.withSession("ios") { assertThat(it).isSameInstanceAs(current) }
        assertThat(creations).isEqualTo(1)
        verify(exactly = 0) { current.maestro.close() }
    }

    // 죽은 드라이버 정리가 실패해도 새 연결을 시도할 수 있어야 한다.
    @Test
    fun `close failure does not prevent reconnection`() {
        val dead = session()
        val fresh = session()
        coEvery { dead.maestro.deviceInfo() } throws unreachable()
        every { dead.maestro.close() } throws IOException("already stopped")
        val created = ArrayDeque(listOf(dead, fresh))
        val manager = McpMaestroSessionManager { created.removeFirst() }
        manager.withSession("ios") { assertThat(it).isSameInstanceAs(fresh) }
    }

    // 새 연결까지 실패하면 같은 호출에서 무한히 드라이버를 다시 띄우지 않는다.
    @Test
    fun `failed replacement is reported once and can be retried next call`() {
        val dead = session()
        val fresh = session()
        coEvery { dead.maestro.deviceInfo() } throws unreachable()
        var creations = 0
        val manager = McpMaestroSessionManager {
            creations++
            when (creations) {
                1 -> dead
                2 -> throw IOException("runner start failed")
                else -> fresh
            }
        }
        assertThrows(IOException::class.java) { manager.withSession("ios") { error("must not execute") } }
        assertThat(creations).isEqualTo(2)
        manager.withSession("ios") { assertThat(it).isSameInstanceAs(fresh) }
    }

    // 실제 기기 없이 세션 교체와 작업 실행 횟수를 검증한다.
    private fun session(): McpMaestroSessionManager.McpMaestroSession {
        val maestro = mockk<Maestro>(relaxed = true)
        return McpMaestroSessionManager.McpMaestroSession(maestro, "ios", null, "ios")
    }

    // XCTest 소켓 종료와 같은 형식의 전송 오류를 만든다.
    private fun unreachable() = DeviceUnreachableException("deviceInfo", IOException("Connection refused"))
}

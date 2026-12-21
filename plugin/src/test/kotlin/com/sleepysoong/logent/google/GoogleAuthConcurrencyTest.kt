package com.sleepysoong.logent.google

import com.sleepysoong.logent.plugin.PluginHost
import com.sleepysoong.logent.plugin.PluginHttpRequest
import com.sleepysoong.logent.plugin.PluginHttpResponse
import com.sleepysoong.logent.plugin.ProcessResult
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleAuthConcurrencyTest {
    private class FakeGoogleHost(
        initialSettings: Map<String, String> = emptyMap(),
        private val failSettingWriteKey: String? = null,
        private val onHttp: suspend (PluginHttpRequest) -> Result<PluginHttpResponse> = {
            Result.failure(UnsupportedOperationException())
        },
    ) : PluginHost {
        override val appVersion: String = "test"
        override val apkPath: String = "/tmp/test.apk"

        val settings = ConcurrentHashMap(initialSettings)
        val httpCount = AtomicInteger(0)

        override fun setting(key: String): String? = settings[key]

        override fun writeSetting(key: String, value: String): Result<Unit> {
            if (key == failSettingWriteKey) {
                return Result.failure(IllegalStateException("설정 저장 실패: $key"))
            }
            settings[key] = value
            return Result.success(Unit)
        }

        override suspend fun http(request: PluginHttpRequest): Result<PluginHttpResponse> {
            httpCount.incrementAndGet()
            return onHttp(request)
        }

        override suspend fun shell(command: String, timeoutSeconds: Int): Result<ProcessResult> =
            Result.failure(UnsupportedOperationException())

        override suspend fun ensureDesktop(): Result<Unit> =
            Result.failure(UnsupportedOperationException())

        override suspend fun readAsset(path: String): Result<ByteArray> =
            Result.failure(UnsupportedOperationException())

        override fun progress(message: String) = Unit
    }

    @Test
    fun `토큰 갱신 중 logout이 실행되면 갱신 토큰과 캐시를 복원하지 않는다`() = runBlocking {
        val httpStarted = CompletableDeferred<Unit>()
        val releaseHttp = CompletableDeferred<Unit>()
        val host = FakeGoogleHost(
            initialSettings = mapOf(
                GoogleAuthKeys.CLIENT_ID to "client-id",
                GoogleAuthKeys.CLIENT_SECRET to "client-secret",
                GoogleAuthKeys.REFRESH_TOKEN to "1//old-refresh",
                GoogleAuthKeys.GRANTED_SCOPE to GoogleScopes.DRIVE_FILE,
            ),
            onHttp = {
                httpStarted.complete(Unit)
                releaseHttp.await()
                Result.success(
                    PluginHttpResponse(
                        status = 200,
                        headers = emptyMap(),
                        body = """{"access_token":"ya29.resurrected","refresh_token":"1//new-refresh","expires_in":3600}""",
                    ),
                )
            },
        )
        val auth = GoogleAuth()

        val refreshJob = async(Dispatchers.Default) {
            auth.refreshAccessToken(host)
        }
        httpStarted.await()

        val logoutResult = auth.logout(host)
        assertTrue(logoutResult.isSuccess)
        assertEquals("", host.setting(GoogleAuthKeys.REFRESH_TOKEN))
        assertEquals("", host.setting(GoogleAuthKeys.GRANTED_SCOPE))

        releaseHttp.complete(Unit)
        val refreshResult = refreshJob.await()

        assertTrue(refreshResult.isFailure)
        assertEquals("", host.setting(GoogleAuthKeys.REFRESH_TOKEN))
        assertFalse(auth.isConnected(host))
        assertTrue(auth.accessToken(host).isFailure)
    }

    @Test
    fun `동시 토큰 갱신 요청은 HTTP 호출을 한 번만 보내고 결과를 공유한다`() = runBlocking {
        val httpStarted = CompletableDeferred<Unit>()
        val releaseHttp = CompletableDeferred<Unit>()
        val host = FakeGoogleHost(
            initialSettings = mapOf(
                GoogleAuthKeys.CLIENT_ID to "client-id",
                GoogleAuthKeys.CLIENT_SECRET to "client-secret",
                GoogleAuthKeys.REFRESH_TOKEN to "1//refresh",
            ),
            onHttp = {
                httpStarted.complete(Unit)
                releaseHttp.await()
                Result.success(
                    PluginHttpResponse(
                        status = 200,
                        headers = emptyMap(),
                        body = """{"access_token":"ya29.fresh","expires_in":3600}""",
                    ),
                )
            },
        )
        val auth = GoogleAuth()

        val first = async(Dispatchers.Default) { auth.refreshAccessToken(host) }
        httpStarted.await()
        val second = async(Dispatchers.Default) { auth.refreshAccessToken(host) }
        releaseHttp.complete(Unit)

        assertEquals("ya29.fresh", first.await().getOrThrow())
        assertEquals("ya29.fresh", second.await().getOrThrow())
        assertEquals(1, host.httpCount.get())
    }

    @Test
    fun `logout은 granted-scope 삭제 실패를 삼키지 않는다`() {
        val host = FakeGoogleHost(
            initialSettings = mapOf(
                GoogleAuthKeys.REFRESH_TOKEN to "1//refresh",
                GoogleAuthKeys.GRANTED_SCOPE to GoogleScopes.DRIVE_FILE,
            ),
            failSettingWriteKey = GoogleAuthKeys.GRANTED_SCOPE,
        )
        val result = GoogleAuth().logout(host)
        assertTrue(result.isFailure)
        assertEquals("", host.setting(GoogleAuthKeys.REFRESH_TOKEN))
    }
}

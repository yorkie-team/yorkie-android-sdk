package dev.yorkie.core

import android.util.Base64
import com.connectrpc.Code
import com.connectrpc.ConnectException
import com.connectrpc.Headers
import com.connectrpc.ResponseMessage
import com.google.rpc.ErrorInfo
import dev.yorkie.api.v1.AttachDocumentResponse
import dev.yorkie.core.MockYorkieService.Companion.TEST_KEY
import dev.yorkie.document.Document
import dev.yorkie.util.YorkieException.Code.ErrDocumentAlreadyAttached
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkStatic
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * Pins the attach-once-more-after-a-token-refresh path (JS `b3d45dc2b`, #1565) against
 * [MockYorkieService]. The mock bypasses `authInterceptor`, so the refresh shows up as
 * [Client.shouldRefreshToken] being set when the resend goes out (the interceptor then passes
 * it to `fetchAuthToken`).
 */
class AttachTokenRetryTest {

    @Before
    fun setUp() {
        mockkStatic(Base64::class)
        every { Base64.encodeToString(any(), any()) } answers {
            java.util.Base64.getEncoder().encodeToString(firstArg<ByteArray>())
        }
        every { Base64.decode(any<String>(), any()) } answers {
            java.util.Base64.getDecoder().decode(firstArg<String>())
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(Base64::class)
    }

    private fun newClient(service: MockYorkieService, withInjector: Boolean = true): Client {
        val client = Client(
            host = "0.0.0.0",
            options = Client.Options(
                key = TEST_KEY,
                apiKey = TEST_KEY,
                fetchAuthToken = if (withInjector) {
                    { _ -> "token" }
                } else {
                    null
                },
            ),
        )
        client.service = service
        return client
    }

    private fun failure(cause: ConnectException) = ResponseMessage.Failure<AttachDocumentResponse>(
        cause = cause,
        headers = emptyMap(),
        trailers = emptyMap(),
    )

    @Test
    fun `attach resends once under a refreshed token after a 401`() = runTest {
        runBlocking {
            val service = spyk(MockYorkieService())
            val client = newClient(service)
            client.activateAsync().await()
            val forceRefreshAtCall = mutableListOf<Boolean>()
            coEvery { service.attachDocument(any(), any()) } coAnswers {
                forceRefreshAtCall += FORCE_REFRESH_HEADER in secondArg<Headers>()
                if (forceRefreshAtCall.size == 1) {
                    failure(unauthenticatedConnectException())
                } else {
                    callOriginal()
                }
            }

            val document = Document("attach-token-retry-ok")
            val result = client.attachDocument(
                document,
                syncMode = Client.SyncMode.Manual,
                disablePresence = true,
            ).await()

            assertTrue(result.isSuccess, "the resend under the refreshed token succeeds")
            assertEquals(listOf(false, true), forceRefreshAtCall)
            assertFalse(
                client.shouldRefreshToken,
                "the refresh rides on the resend's own request, not the shared flag",
            )
            assertTrue(client.isActive, "the 401 must not tear the client down")

            client.deactivateAsync().await()
            client.close()
        }
    }

    @Test
    fun `the presence-base resend after the forced refresh does not refresh again`() = runTest {
        runBlocking {
            val service = spyk(MockYorkieService())
            val client = newClient(service)
            client.activateAsync().await()
            val documentKey = "attach-token-retry-presence-base"
            // The forced resend is answered ErrPresenceBaseUnavailable by the mock; the
            // presence-base recovery then resends a rebuilt pack, which succeeds.
            service.presenceBaseUnavailableOnceKeys += documentKey
            val forceRefreshAtCall = mutableListOf<Boolean>()
            coEvery { service.attachDocument(any(), any()) } coAnswers {
                forceRefreshAtCall += FORCE_REFRESH_HEADER in secondArg<Headers>()
                if (forceRefreshAtCall.size == 1) {
                    failure(unauthenticatedConnectException())
                } else {
                    callOriginal()
                }
            }

            val document = Document(documentKey)
            val result = client.attachDocument(
                document,
                syncMode = Client.SyncMode.Manual,
                disablePresence = true,
            ).await()

            assertTrue(result.isSuccess, "the presence-base resend succeeds")
            // 401, forced resend (presence base unavailable), presence-base resend: the
            // marker (one injector refresh) rides on the forced resend only.
            assertEquals(listOf(false, true, false), forceRefreshAtCall)
            assertTrue(service.presenceBaseUnavailableOnceKeys.isEmpty())
            assertTrue(client.isActive)

            client.deactivateAsync().await()
            client.close()
        }
    }

    @Test
    fun `attach throws the second 401 without handling it again`() = runTest {
        runBlocking {
            val service = spyk(MockYorkieService())
            val client = newClient(service)
            client.activateAsync().await()
            coEvery {
                service.attachDocument(any(), any())
            } returns failure(unauthenticatedConnectException())

            val document = Document("attach-token-retry-401-twice")
            val result = client.attachDocument(
                document,
                syncMode = Client.SyncMode.Manual,
                disablePresence = true,
            ).await()

            assertTrue(result.isFailure)
            coVerify(exactly = 2) { service.attachDocument(any(), any()) }
            assertTrue(client.isActive, "a second 401 is thrown, not handled: no teardown")
            assertTrue(client.shouldRefreshToken, "the next request asks for a fresh token")

            client.deactivateAsync().await()
            client.close()
        }
    }

    @Test
    fun `attach throws the injector's rejection of the refresh without handling it`() = runTest {
        runBlocking {
            val service = spyk(MockYorkieService())
            val client = newClient(service)
            client.activateAsync().await()
            val injectorError = IllegalStateException("token endpoint down")
            var calls = 0
            coEvery { service.attachDocument(any(), any()) } coAnswers {
                if (++calls == 1) {
                    failure(unauthenticatedConnectException())
                } else {
                    failure(
                        ConnectException(
                            Code.UNKNOWN,
                            exception = AuthTokenInjectorException(injectorError),
                        ),
                    )
                }
            }

            val document = Document("attach-token-retry-injector-rejects")
            val result = client.attachDocument(
                document,
                syncMode = Client.SyncMode.Manual,
                disablePresence = true,
            ).await()

            assertEquals(injectorError, result.exceptionOrNull())
            assertEquals(2, calls)
            assertTrue(client.isActive)
            assertTrue(client.shouldRefreshToken, "the next request asks for a fresh token")

            client.deactivateAsync().await()
            client.close()
        }
    }

    @Test
    fun `attach returns the injector's rejection as is when it reads like a server refusal`() =
        runTest {
            runBlocking {
                val service = spyk(MockYorkieService())
                val client = newClient(service)
                client.activateAsync().await()
                // A token API that is itself a Connect service can answer with any code. Taken for
                // the server's, this one would become a YorkieException, which is not retryable.
                val rejection = mockk<ConnectException>(relaxed = true) {
                    every { code } returns Code.FAILED_PRECONDITION
                    every { unpackedDetails(ErrorInfo::class) } returns listOf(
                        ErrorInfo.newBuilder()
                            .putMetadata("code", ErrDocumentAlreadyAttached.codeString)
                            .build(),
                    )
                }
                markInjectorError(rejection)
                coEvery { service.attachDocument(any(), any()) } returns failure(
                    ConnectException(
                        Code.UNKNOWN,
                        exception = AuthTokenInjectorException(rejection),
                    ),
                )

                val error = client.attachDocument(
                    Document("attach-injector-already-attached"),
                    syncMode = Client.SyncMode.Manual,
                    disablePresence = true,
                ).await().exceptionOrNull()

                assertSame(rejection, error)
                assertTrue(isRetryableError(rejection))

                client.deactivateAsync().await()
                client.close()
            }
        }

    @Test
    fun `attach does not resend a 401 when no token injector is configured`() = runTest {
        runBlocking {
            val service = spyk(MockYorkieService())
            val client = newClient(service, withInjector = false)
            client.activateAsync().await()
            coEvery {
                service.attachDocument(any(), any())
            } returns failure(unauthenticatedConnectException())

            val document = Document("attach-token-retry-no-injector")
            val result = client.attachDocument(
                document,
                syncMode = Client.SyncMode.Manual,
                disablePresence = true,
            ).await()

            assertTrue(result.isFailure)
            coVerify(exactly = 1) { service.attachDocument(any(), any()) }
            assertFalse(client.isActive, "without an injector a one-shot 401 still tears down")

            client.close()
        }
    }

    @Test
    fun `attach does not resend a failure that is not a 401`() = runTest {
        runBlocking {
            val service = spyk(MockYorkieService())
            val client = newClient(service)
            client.activateAsync().await()
            coEvery {
                service.attachDocument(any(), any())
            } returns failure(clientNotFoundConnectException())

            val result = client.attachDocument(
                Document("attach-token-retry-other-error"),
                syncMode = Client.SyncMode.Manual,
                disablePresence = true,
            ).await()

            assertTrue(result.isFailure)
            coVerify(exactly = 1) { service.attachDocument(any(), any()) }

            client.close()
        }
    }

    /**
     * Interceptor-level pin: [MockYorkieService] bypasses `authInterceptor`, so this drives a
     * real [Client] over a stub OkHttp layer (no network). The injector must see
     * `fetchAuthToken(true)` exactly once for the attach's 401 -> resend path, and the
     * internal marker must never reach the wire.
     */
    @Test
    fun `the injector is asked to refresh exactly once for an attach 401 and its resend`() =
        runTest {
            runBlocking {
                val injectorArgs = Collections.synchronizedList(mutableListOf<Boolean>())
                val wire = Collections.synchronizedList(mutableListOf<Pair<String, Headers>>())
                val errorInfo = com.google.rpc.ErrorInfo.newBuilder()
                    .putMetadata("code", "ErrUnauthenticated")
                    .build()
                val detail = java.util.Base64.getEncoder().withoutPadding()
                    .encodeToString(errorInfo.toByteArray())
                val stub = Interceptor { chain ->
                    val request = chain.request()
                    val path = request.url.encodedPath
                    wire += path to request.headers.toMultimap()
                    val builder = Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                    if (path.endsWith("/ActivateClient")) {
                        val body = dev.yorkie.api.v1.ActivateClientResponse.newBuilder()
                            .setClientId("000000000000000000000001")
                            .setActorId("000000000000000000000002")
                            .build().toByteArray()
                        builder.code(200).message("OK")
                            .header("content-type", "application/proto")
                            .body(body.toResponseBody("application/proto".toMediaType()))
                    } else {
                        val json = """{"code":"unauthenticated","message":"expired",""" +
                            """"details":[{"type":"google.rpc.ErrorInfo","value":"$detail"}]}"""
                        builder.code(401).message("Unauthorized")
                            .header("content-type", "application/json")
                            .body(json.toResponseBody("application/json".toMediaType()))
                    }
                    builder.build()
                }
                val client = Client(
                    host = "http://stub.invalid",
                    options = Client.Options(
                        key = TEST_KEY,
                        apiKey = TEST_KEY,
                        fetchAuthToken = { refresh ->
                            injectorArgs += refresh
                            "token-${injectorArgs.size}"
                        },
                    ),
                    unaryClient = OkHttpClient.Builder().addInterceptor(stub).build(),
                )
                assertTrue(client.activateAsync().await().isSuccess)

                val result = client.attachDocument(
                    Document("attach-token-retry-wire"),
                    syncMode = Client.SyncMode.Manual,
                    disablePresence = true,
                ).await()

                assertTrue(result.isFailure, "every attach is answered 401 here")
                // activate(false), attach(false), resend(true): one refresh, no more.
                assertEquals(listOf(false, false, true), injectorArgs.toList())
                val attaches = wire.filter { it.first.endsWith("/AttachDocument") }
                assertEquals(2, attaches.size)
                assertEquals(
                    listOf("token-2", "token-3"),
                    attaches.map { it.second["authorization"]?.single() },
                )
                assertTrue(
                    wire.none { (_, headers) ->
                        headers.keys.any { it.contains("x-yorkie-internal") }
                    },
                    "internal markers never reach the wire",
                )
                assertTrue(client.isActive)

                client.close()
            }
        }
}

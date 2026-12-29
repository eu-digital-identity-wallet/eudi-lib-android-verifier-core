/*
 * Copyright (c) 2025 European Commission
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package eu.europa.ec.eudi.verifier.core.statium

import eu.europa.ec.eudi.statium.Status
import eu.europa.ec.eudi.statium.VerifyStatusListTokenJwtSignature
import eu.europa.ec.eudi.verifier.core.response.DeviceResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.mockk.mockk
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.DeflaterOutputStream
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import org.multipaz.cbor.Bstr
import org.multipaz.cbor.Cbor
import org.multipaz.cbor.CborArray
import org.multipaz.cbor.CborMap
import org.multipaz.cbor.DataItem
import org.multipaz.cbor.Tagged
import org.multipaz.cbor.Tstr
import org.multipaz.cbor.Uint

class DocumentStatusResolverImplTest {

    private val requestedLists = mutableListOf<String>()

    @Test
    fun `documents are checked concurrently and results keep the order of the documents`() = runBlocking {
        val lastRequested = CompletableDeferred<Unit>()
        val resolver = resolver { uri ->
            when (uri) {
                // answers only once the status list of the last document has been requested
                LIST_1 -> lastRequested.await()
                LIST_3 -> lastRequested.complete(Unit)
            }
            if (uri == LIST_2) INVALID else VALID
        }

        val result = withTimeout(10.seconds) {
            resolver.resolveStatus(deviceResponse(LIST_1, LIST_2, LIST_3))
        }

        assertEquals(listOf(Status.Valid, Status.Invalid, Status.Valid), result.map { it.getOrThrow() })
    }

    @Test
    fun `status list that does not answer fails only its own document`() = runBlocking {
        checkStalledList { "" }
    }

    @Test
    fun `status list that stops in the middle of its answer fails only its own document`() = runBlocking {
        checkStalledList { answer -> answer.dropLast(10) }
    }

    /** Two of three status lists stop after [sent], in repeated calls that must not slow each other down. */
    private suspend fun checkStalledList(sent: (answer: String) -> String) = StatusListServer(sent).use { server ->
        val resolver = resolver(HttpClient {
            install(HttpTimeout) {
                requestTimeoutMillis = 500
                socketTimeoutMillis = 500
            }
        })
        val response = deviceResponse(server.stalling, server.answering, server.stalling)

        repeat(5) {
            val (result, time) = measureTimedValue { resolver.resolveStatus(response) }

            assertTrue(result[0].isFailure)
            assertEquals(Status.Valid, result[1].getOrThrow())
            assertTrue(result[2].isFailure)
            assertTrue(time < STALL / 2, "took $time")
        }
    }

    @Test
    fun `number of documents that are checked at the same time is limited`() = runBlocking {
        val running = AtomicInteger()
        val peak = AtomicInteger()
        val resolver = resolver {
            peak.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            delay(50.milliseconds)
            running.decrementAndGet()
            VALID
        }

        val result = resolver.resolveStatus(deviceResponse(*Array(30) { "https://status.example/$it" }))

        assertEquals(List(30) { Status.Valid }, result.map { it.getOrThrow() })
        assertEquals(8, peak.get())
    }

    @Test
    fun `resolving a single document contacts only its status list`() = runBlocking {
        val resolver = resolver { uri -> if (uri == LIST_2) INVALID else VALID }

        val result = resolver.resolveStatus(deviceResponse(LIST_1, LIST_2, LIST_3), 1)

        assertEquals(Status.Invalid, result.getOrThrow())
        assertEquals(listOf(LIST_2), requestedLists)
    }

    @Test
    fun `resolving a document that is not in the response throws without contacting a status list`() {
        val resolver = resolver { VALID }

        assertFailsWith<IllegalArgumentException> {
            runBlocking { resolver.resolveStatus(deviceResponse(LIST_1), 1) }
        }
        assertEquals(emptyList(), requestedLists)
    }

    @Test
    fun `time limit of the caller cancels the call instead of failing a document`() {
        val resolver = resolver { awaitCancellation() }
        val calls = listOf<suspend () -> Any>(
            { resolver.resolveStatus(deviceResponse(LIST_1, LIST_2)) },
            { resolver.resolveStatus(deviceResponse(LIST_1, LIST_2), 0) },
        )

        calls.forEach { call ->
            var outcome: Result<Any>? = null
            runBlocking {
                withTimeoutOrNull(500.milliseconds) { outcome = runCatching { call() } }
            }
            assertIs<CancellationException>(outcome?.exceptionOrNull())
        }
    }

    @Test
    fun `resolver without support for single documents fails without checking the others`() = runBlocking<Unit> {
        val resolver = object : DocumentStatusResolver {
            override suspend fun resolveStatus(response: DeviceResponse): List<Result<Status>> =
                error("must not be called")
        }

        val result = resolver.resolveStatus(deviceResponse(LIST_1, LIST_2), 0)

        assertIs<UnsupportedOperationException>(result.exceptionOrNull())
    }

    /** Resolver whose status lists answer with the status that [answer] returns for their URI. */
    private fun resolver(answer: suspend (uri: String) -> Int) = resolver(HttpClient(MockEngine { request ->
        val uri = request.url.toString()
        synchronized(requestedLists) { requestedLists += uri }
        respond(
            content = statusListToken(uri, answer(uri)),
            headers = headersOf(HttpHeaders.ContentType, "application/statuslist+jwt"),
        )
    }))

    private fun resolver(httpClient: HttpClient) = DocumentStatusResolver(
        verifySignature = VerifyStatusListTokenJwtSignature { _, _ -> Result.success(Unit) },
        ktorHttpClient = httpClient,
    )

    /** Local server for the default engine: [stalling] sends only the part [sent] of its answer for [STALL]. */
    private inner class StatusListServer(private val sent: (answer: String) -> String) : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val answering = "http://127.0.0.1:${socket.localPort}/answering"
        val stalling = "http://127.0.0.1:${socket.localPort}/stalling"

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val connection = runCatching { socket.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { runCatching { connection.use(::answer) } }
                }
            }
        }

        private fun answer(connection: Socket) {
            val request = connection.getInputStream().bufferedReader()
            val stalls = request.readLine().contains("/stalling")
            while (request.readLine().isNotEmpty()) Unit
            val body = statusListToken(if (stalls) stalling else answering, VALID)
            val answer = "HTTP/1.1 200 OK\r\nContent-Type: application/statuslist+jwt\r\n" +
                    "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
            connection.getOutputStream().run {
                write((if (stalls) sent(answer) else answer).toByteArray())
                flush()
            }
            if (stalls) Thread.sleep(STALL.inWholeMilliseconds)
        }

        override fun close() = socket.close()
    }

    /** Device response with one document for each of [statusLists], reduced to what the resolver reads. */
    private fun deviceResponse(vararg statusLists: String) = DeviceResponse(
        deviceResponse = mockk(),
        deviceResponseBytes = Cbor.encode(
            cborMap("documents" to CborArray(statusLists.map { document(it) }.toMutableList()))
        ),
    )

    private fun document(statusList: String): DataItem {
        val mso = cborMap(
            "status" to cborMap(
                "status_list" to cborMap("idx" to Uint(0u), "uri" to Tstr(statusList))
            )
        )
        val payload = Cbor.encode(Tagged(Tagged.ENCODED_CBOR, Bstr(Cbor.encode(mso))))
        val issuerAuth = CborArray(
            mutableListOf(Bstr(byteArrayOf()), CborMap(mutableMapOf()), Bstr(payload), Bstr(ByteArray(64)))
        )
        return cborMap("issuerSigned" to cborMap("issuerAuth" to issuerAuth))
    }

    private fun cborMap(vararg entries: Pair<String, DataItem>) =
        CborMap(entries.associate<_, DataItem, _> { (key, value) -> Tstr(key) to value }.toMutableMap())

    /** Unsigned status list token of [uri] with [status] at index 0. */
    private fun statusListToken(uri: String, status: Int): String {
        val list = ByteArrayOutputStream()
            .also { out -> DeflaterOutputStream(out).use { it.write(byteArrayOf(status.toByte())) } }
            .toByteArray()
        val header = """{"alg":"ES256","typ":"statuslist+jwt"}"""
        val payload = """{"sub":"$uri","iat":${Clock.System.now().epochSeconds},""" +
                """"status_list":{"bits":1,"lst":"${base64Url(list)}"}}"""
        return listOf(header.toByteArray(), payload.toByteArray(), ByteArray(64)).joinToString(".") { base64Url(it) }
    }

    private fun base64Url(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private companion object {
        const val LIST_1 = "https://status.example/1"
        const val LIST_2 = "https://status.example/2"
        const val LIST_3 = "https://status.example/3"
        const val VALID = 0
        const val INVALID = 1
        val STALL = 5.seconds
    }
}

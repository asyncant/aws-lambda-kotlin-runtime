package com.asyncant.aws.lambda.runtime

import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD

// In a separate thread, so that a test blocked on a socket fails instead of hanging.
@Timeout(10, unit = SECONDS, threadMode = SEPARATE_THREAD)
internal class LambdaRuntimeTest {
  private class ProcessExit(val status: Int) : RuntimeException()

  private val invocation = "/2018-06-01/runtime/invocation"
  private var runtimeApi: FakeRuntimeApi? = null

  @AfterTest
  fun closeRuntimeApi() {
    runtimeApi?.close()
  }

  private fun serve(
    vararg events: String,
    failErrors: Boolean = false,
    handler: (event: String) -> String,
  ): FakeRuntimeApi {
    val api = FakeRuntimeApi(events.toList(), failErrors).also { runtimeApi = it }
    assertExits(api.address, handler)
    return api
  }

  private fun assertExits(address: String, handler: (event: String) -> String) {
    val exit = assertFailsWith<ProcessExit> {
      serveInvocations(address, { throw ProcessExit(it) }) { event, _ ->
        handler(event.decodeToString()).encodeToByteArray()
      }
    }
    assertEquals(1, exit.status)
  }

  @Test
  fun `serves the invocations until the runtime API fails`() {
    val api = serve("a", "b") { it.uppercase() }

    assertEquals(
      listOf(
        "GET $invocation/next",
        "POST $invocation/request-0/response A",
        "GET $invocation/next",
        "POST $invocation/request-1/response B",
        "GET $invocation/next",
      ),
      api.requests.map { it.toString() },
    )
  }

  @Test
  fun `reports an exception of the handler and serves the next invocations`() {
    val api = serve("fail", "b") { if (it == "fail") throw IllegalStateException("boom") else it.uppercase() }

    assertEquals(
      listOf(
        "GET $invocation/next",
        """POST $invocation/request-0/error {"errorMessage":"boom","errorType":"UnhandledException"}""",
        "GET $invocation/next",
        "POST $invocation/request-1/response B",
        "GET $invocation/next",
      ),
      api.requests.map { it.toString() },
    )
    assertEquals("Unhandled", api.requests[1].headers["Lambda-Runtime-Function-Error-Type"])
  }

  @Test
  fun `reports a throwable that is not an error and serves the next invocations`() {
    val api = serve("fail", "b") { if (it == "fail") throw Throwable("not an error") else it.uppercase() }

    assertEquals(
      listOf(
        "GET $invocation/next",
        """POST $invocation/request-0/error {"errorMessage":"not an error","errorType":"UnhandledException"}""",
        "GET $invocation/next",
        "POST $invocation/request-1/response B",
        "GET $invocation/next",
      ),
      api.requests.map { it.toString() },
    )
  }

  @Test
  fun `reports an error of the handler and exits`() {
    val api = serve("a", "b") { throw StackOverflowError("too deep") }

    assertEquals(
      listOf(
        "GET $invocation/next",
        """POST $invocation/request-0/error {"errorMessage":"too deep","errorType":"UnhandledException"}""",
      ),
      api.requests.map { it.toString() },
    )
  }

  @Test
  fun `exits when the error of the handler cannot be reported`() {
    val api = serve("a", failErrors = true) { throw StackOverflowError("too deep") }

    assertTrue(api.requests.last().path.endsWith("/request-0/error"))
  }

  @Test
  fun `exits when the runtime API cannot be reached`() {
    val closedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

    assertExits("127.0.0.1:$closedPort") { it }
  }
}

/**
 * Runtime API that serves [events], then answers 500 to the next `/next`. With [failErrors], it closes the connection
 * instead of answering an `/error`.
 */
private class FakeRuntimeApi(private val events: List<String>, private val failErrors: Boolean = false) :
  AutoCloseable {
  class Request(val method: String, val path: String, val headers: Map<String, String>, val body: String) {
    override fun toString() = listOf(method, path, body).filter { it.isNotEmpty() }.joinToString(" ")
  }

  private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
  val address = "${server.inetAddress.hostAddress}:${server.localPort}"
  val requests = CopyOnWriteArrayList<Request>()

  init {
    thread(isDaemon = true) {
      // Serves the connections one after the other, a client reconnecting included: none is left waiting.
      var served = 0
      while (!server.isClosed) {
        runCatching {
          server.accept().use { socket ->
            served = serve(socket.getInputStream(), socket.getOutputStream()::write, served)
          }
        }
      }
    }
  }

  /** Serves the requests of one connection, the first [alreadyServed] events being served; returns the events served. */
  private fun serve(input: InputStream, write: (ByteArray) -> Unit, alreadyServed: Int): Int {
    var served = alreadyServed
    while (true) {
      val request = readRequest(input) ?: return served
      requests += request
      if (request.path.endsWith("/next")) {
        if (served == events.size) {
          write(response(500, ""))
          return served
        }
        write(response(200, events[served], "Lambda-Runtime-Aws-Request-Id" to "request-$served",
          "Lambda-Runtime-Deadline-Ms" to "${System.currentTimeMillis() + 10_000}",
          "Lambda-Runtime-Invoked-Function-Arn" to "arn:aws:lambda:eu-west-3:123:function:test"))
        served++
      } else if (failErrors && request.path.endsWith("/error")) {
        return served // closes the connection without answering
      } else {
        write(response(202, """{"status":"OK"}"""))
      }
    }
  }

  private fun readRequest(input: InputStream): Request? {
    val head = StringBuilder()
    while (!head.endsWith("\r\n\r\n")) {
      val byte = input.read()
      if (byte == -1) return null
      head.append(byte.toChar())
    }
    val lines = head.trim().lines().map { it.trimEnd('\r') }
    val (method, path) = lines.first().split(' ')
    val headers = lines.drop(1).associate { it.substringBefore(": ") to it.substringAfter(": ") }
    val body = input.readNBytes(headers["Content-Length"]?.toInt() ?: 0).decodeToString()
    return Request(method, path, headers, body)
  }

  private fun response(status: Int, body: String, vararg headers: Pair<String, String>): ByteArray {
    val data = body.encodeToByteArray()
    val head = "HTTP/1.1 $status Status\r\n" +
      headers.joinToString("") { "${it.first}: ${it.second}\r\n" } +
      "Content-Length: ${data.size}\r\n\r\n"
    return head.encodeToByteArray() + data
  }

  override fun close() = server.close()
}

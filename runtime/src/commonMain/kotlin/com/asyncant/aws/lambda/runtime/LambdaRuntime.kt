package com.asyncant.aws.lambda.runtime

import com.asyncant.platform.exitProcess
import com.asyncant.platform.requireEnv

/** Convenience wrapper around [runBinaryLambda] that accepts [String]s and ignores the event context. */
inline fun runLambda(crossinline handler: (String) -> String) = runLambda { event, _ -> handler.invoke(event) }

/** Convenience wrapper around [runBinaryLambda] that accepts [String]s. */
inline fun runLambda(crossinline handler: (event: String, context: EventContext) -> String) {
  runBinaryLambda { event, context -> handler.invoke(event.decodeToString(), context).encodeToByteArray() }
}

/**
 * Waits for lambda invocation events to arrive and calls the given handler for each event and returns the handlers
 * result as the result of the invocation.
 *
 * @param handler Lambda invocation handler that accepts two parameters, first being a ByteArray-based event and second
 *   an event context. The result returned by the handler is returned as the result of the Lambda invocation.
 *   When the handler throws an [Exception], the invocation is reported as failed with its message, and the next
 *   invocations are still served. When it throws an [Error], or when the runtime API fails, the invocation is reported
 *   as failed if possible, and the process exits: other threads could otherwise keep it alive without asking for the
 *   next invocation, until the timeout of the function.
 */
inline fun runBinaryLambda(crossinline handler: (event: ByteArray, context: EventContext) -> ByteArray) {
  serveInvocations(requireEnv("AWS_LAMBDA_RUNTIME_API"), ::exitProcess, handler)
}

/**
 * The loop of [runBinaryLambda], served by the runtime API at [runtimeApi] (`host:port`), that calls [exit] instead of
 * returning: tests replace it, as exiting would stop them.
 */
@PublishedApi
internal inline fun serveInvocations(
  runtimeApi: String,
  exit: (status: Int) -> Nothing,
  crossinline handler: (event: ByteArray, context: EventContext) -> ByteArray,
): Nothing {
  var httpClient: AwsLambdaRuntimeHttp11Client? = null
  try {
    try {
      httpClient = AwsLambdaRuntimeHttp11Client(runtimeApi)
      val client = LambdaClient(httpClient)
      while (true) {
        val event = client.retrieveNextEvent()
        val result = try {
          handler(event.data, event.context)
        } catch (e: Throwable) {
          if (e is Error) {
            // The state of the process can no longer be trusted: report the invocation and stop.
            try {
              client.sendError(event.context, "UnhandledException", e.message ?: e.stackTraceToString())
            } catch (sendFailure: Throwable) {
              e.addSuppressed(sendFailure)
            }
            throw e
          }
          e.printStackTrace()
          client.sendError(event.context, "UnhandledException", e.message ?: e.stackTraceToString())
          continue
        }
        client.sendResponse(event.context, result)
      }
    } catch (e: Throwable) {
      // Only reached on an Error of the handler or a failure of the runtime API.
      e.printStackTrace()
    }
  } finally {
    // Leaving the function does not stop a process kept alive by other threads (e.g. on the JVM), which would then
    // only end at the timeout of the function: exit, even if printing or closing fails, so that Lambda reports the
    // error and starts a new environment.
    try {
      httpClient?.close()
    } finally {
      exit(1)
    }
  }
}

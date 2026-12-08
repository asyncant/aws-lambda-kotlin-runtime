package com.asyncant.platform

/**
 * Terminates the current process with the given [status], even if other threads are still running.
 *
 * The JVM and Native implementations are the same: `kotlin.system.exitProcess` exists on both platforms, but is not
 * declared in the common standard library, so common code cannot call it.
 */
@PublishedApi
internal expect fun exitProcess(status: Int): Nothing

package com.asyncant.platform

@PublishedApi
internal actual fun exitProcess(status: Int): Nothing = kotlin.system.exitProcess(status)

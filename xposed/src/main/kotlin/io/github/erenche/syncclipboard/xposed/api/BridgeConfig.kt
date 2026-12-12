package io.github.erenche.syncclipboard.xposed.api

import io.github.erenche.syncclipboard.common.model.*

/** Only the app and daemon receive endpoint URLs, identities and credentials in Root mode. */
fun AppConfig.forClipboardBridge(): AppConfig {
    if (!useRootNetworkModule) return this
    val server = activeServer()
    val target = server?.let { ServerConfig(type = it.type, url = "module://${it.moduleKey()}") }
    return copy(servers = listOfNotNull(target), activeServerIndex = if (target == null) -1 else 0)
}

private val reference = Regex("module://[a-f0-9]{64}")
internal fun ServerConfig.moduleKey() =
    if (reference.matches(url)) url.removePrefix("module://") else storageKey()

internal fun AppConfig.bridgeKey(): String =
    if (useRootNetworkModule) activeServer()?.moduleKey() ?: "local" else serverStorageKey()

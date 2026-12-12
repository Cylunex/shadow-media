package com.shadow.media

import com.shadow.media.library.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

internal data class MdcDiscovery(val connections: List<CatalogConnection>, val failedAccounts: List<String>)

internal fun readMdcConnections(
    manual: () -> List<CatalogConnection>, shared: () -> List<CatalogConnection>,
): MdcDiscovery {
    val failed = mutableListOf<String>()
    fun read(name: String, load: () -> List<CatalogConnection>) = try { load() }
    catch (e: CancellationException) { throw e }
    catch (_: IllegalStateException) { failed += name; emptyList() }
    return MdcDiscovery(read("手动 MDC 来源", manual) + read("统一账号", shared), failed)
}

/** Service connections reference the existing encrypted account; never copy refresh tokens. */
internal class SharedMdcSessions(
    private val novel: NovelRepository,
    private val timeoutMs: Long = 10_000,
    private val fetch: suspend (CatalogConnection) -> JSONObject = { novel.live(it, listOf("services")) },
) {
    private data class Discovery(
        val account: CatalogConnection,
        val service: CatalogConnection?,
        val verifiedAt: Long?,
    )

    private val discoveryLock = Mutex()
    @Volatile private var discovered = emptyMap<String, Discovery>()

    // Login, account replacement and logout matter. Token rotation alone must not restart discovery.
    val accountChanges = novel.store.connectedProviderIds { account ->
        if (account.oidcIssuer.isBlank() || account.oidcSubject.isBlank()) ""
        else "${account.id}:${account.handoffAccount()}:${account.name}"
    }.map { it.filter(String::isNotEmpty).sorted() }.distinctUntilChanged()

    fun connections(): List<CatalogConnection> {
        val snapshot = discovered
        if (snapshot.isEmpty()) return emptyList()
        val accounts = novel.availableConnections().associateBy { it.id }
        return snapshot.values.mapNotNull { row ->
            val account = accounts[row.account.id] ?: return@mapNotNull null
            row.service?.takeIf { account.oidcAuthState.isNotBlank() && account.retainsAccountOf(row.account) }
        }
    }

    suspend fun discover(force: Boolean = false): List<String> = withContext(Dispatchers.IO) {
        discoveryLock.withLock {
            val accounts = novel.availableConnections().filter {
                it.oidcIssuer.isNotBlank() && it.oidcAuthState.isNotBlank() && it.oidcSubject.isNotBlank()
            }
            val limit = Semaphore(3)
            val rows = accounts.map { account ->
                async {
                    val previous = discovered["shared-mdc:${account.id}"]?.takeIf { account.retainsAccountOf(it.account) }
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (!force && previous?.account?.name == account.name &&
                        previous.verifiedAt?.let { now - it in 0 until 60_000L } == true) previous
                    else limit.withPermit { lookup(account, previous) }
                }
            }.awaitAll()
            currentCoroutineContext().ensureActive()
            discovered = rows.associateBy { "shared-mdc:${it.account.id}" }
            rows.filter { it.verifiedAt == null }.map { it.account.name }
        }
    }

    private suspend fun lookup(account: CatalogConnection, previous: Discovery?): Discovery {
        // Only retain the identity needed to re-check the encrypted account when a token is requested.
        val identity = account.copy(oidcAuthState = "", password = "", token = "")
        return try {
            val manifest = withTimeoutOrNull(timeoutMs) { fetch(account) }
                ?: throw java.io.IOException("统一服务发现超时")
            Discovery(identity, sharedMdcConnection(account, manifest), android.os.SystemClock.elapsedRealtime())
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val status = (e as? NovelApiException)?.status
            if (status == 404) return Discovery(identity, null, android.os.SystemClock.elapsedRealtime())
            val transient = e is java.io.IOException && (status == null || status >= 500 || status == 408 || status == 429)
            Discovery(identity, previous?.service?.takeIf { transient }, null)
        }
    }

    suspend fun token(connection: CatalogConnection, rejected: String?): String {
        val row = discovered[connection.id] ?: throw java.io.IOException("统一服务连接已失效，请重新打开 MDC")
        if (connection != row.service) throw java.io.IOException("统一服务地址已变化，请重新打开 MDC")
        return novel.oidc.tokenAfterRejection(row.account, rejected)
    }
}

internal fun CatalogConnection.isSharedMdc() = id.startsWith("shared-mdc:")

internal fun sharedMdcConnection(account: CatalogConnection, manifest: JSONObject): CatalogConnection? {
    val row = manifest.novelObjects("services").singleOrNull { it.optString("id") == "mdc" } ?: return null
    val base = account.base()
    val url = row.getString("base_url").toHttpUrl()
    val expected = base.newBuilder().addPathSegments("services/mdc/").build()
    require(base.isHttps && url == expected) { "统一服务必须使用已登录账号的同源服务入口" }
    return CatalogConnection(id = "shared-mdc:${account.id}", name = "Shadow MDC · ${account.name}",
        kind = CatalogKind.OPDS, url = url.toString(),
        username = "shared-" + java.util.UUID.nameUUIDFromBytes(
            "${account.oidcIssuer}\u0000${account.oidcSubject}".toByteArray(Charsets.UTF_8)))
}

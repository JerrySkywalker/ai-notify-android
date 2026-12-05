package io.github.jerryskywalker.ainotify.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

const val LOCAL_WATCH_PORT = 38159
private const val QR_PREFIX = "ainotify-watch:v1:"
private const val FRAME_LIMIT = 820 * 1024
private const val KEY_BYTES = 32
private const val NONCE_BYTES = 12
private const val CHALLENGE_BYTES = 16
private const val INVITE_MILLIS = 120_000L
private val entropy = SecureRandom()

@Serializable
class LocalWatchPeer(val id: String, val address: String, val key: String, val phone: String) {
    internal fun secret(): ByteArray = Base64.getUrlDecoder().decode(key).also { require(it.size == KEY_BYTES) }

    fun validate(): LocalWatchPeer {
        require(isWatchManagementId(id) && privateAddress(address) != null && phone.length in 1..48)
        secret()
        return this
    }

    companion object {
        fun create(context: Context, phone: String): LocalWatchPeer =
            LocalWatchPeer(UUID.randomUUID().toString(), wifi(context).second.hostAddress!!,
                encode(random(KEY_BYTES)), phone.filterNot { it.isISOControl() }.take(48).ifBlank { "Android" }).validate()
    }
}

class LocalWatchInvitation private constructor(internal val address: Inet4Address, internal val port: Int, internal val key: ByteArray) {
    fun qr(): String = QR_PREFIX + encode(ByteBuffer.allocate(38).put(address.address).putShort(port.toShort()).put(key).array())

    companion object {
        internal fun issue(address: Inet4Address, port: Int) = LocalWatchInvitation(address, port, random(KEY_BYTES))

        fun parse(text: String): LocalWatchInvitation {
            require(text.startsWith(QR_PREFIX) && text.length == QR_PREFIX.length + 51)
            val bytes = Base64.getUrlDecoder().decode(text.removePrefix(QR_PREFIX))
            require(bytes.size == 38)
            val input = ByteBuffer.wrap(bytes)
            val address = InetAddress.getByAddress(ByteArray(4).also { input.get(it) }) as Inet4Address
            val port = input.short.toInt() and 0xffff
            require(address.isSiteLocalAddress && port >= 1024)
            return LocalWatchInvitation(address, port, ByteArray(KEY_BYTES).also { input.get(it) })
        }
    }
}

class LocalWatchPairing private constructor(val invitation: LocalWatchInvitation, private val server: ServerSocket) : Closeable {
    @Volatile private var active: Socket? = null
    private val expires = elapsed() + INVITE_MILLIS

    suspend fun await(confirm: suspend (LocalWatchPeer) -> Boolean): Boolean = withContext(Dispatchers.IO) {
        while (elapsed() < expires) {
            currentCoroutineContext().ensureActive()
            val socket = try { server.accept() } catch (_: SocketTimeoutException) { continue }
            socket.use {
                active = socket
                try {
                    val channel = Channel.server(socket, invitation.key, "pair")
                    val peer = wireJson.decodeFromString<LocalWatchPeer>(channel.read(minOf(expires, elapsed() + 2_500))).validate()
                    if (elapsed() >= expires) return@withContext false
                    server.close()
                    val approved = confirm(peer)
                    channel.write(if (approved) "accepted" else "declined")
                    return@withContext approved
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (server.isClosed) return@withContext false
                } finally {
                    active = null
                }
            }
        }
        false
    }

    override fun close() {
        server.close()
        active?.close()
    }

    companion object {
        fun open(context: Context): LocalWatchPairing {
            val server = listenOnWatchWifi(context, 0)
            return LocalWatchPairing(LocalWatchInvitation.issue(server.inetAddress as Inet4Address, server.localPort), server)
        }
    }
}

suspend fun bindLocalWatch(context: Context, invitation: LocalWatchInvitation, phone: String): LocalWatchPeer? =
    withContext(Dispatchers.IO) {
        val offer = LocalWatchPeer.create(context, phone)
        wifi(context).first.socketFactory.createSocket().use { socket ->
            socket.connect(InetSocketAddress(invitation.address, invitation.port), 4_000)
            val link = Channel.client(socket, invitation.key, "pair")
            link.write(wireJson.encodeToString(offer))
            offer.takeIf { link.read(elapsed() + 35_000) == "accepted" }
        }
    }

@Serializable data class LocalWatchRequest(val stream: String? = null, val eventId: String? = null,
    val configuration: WatchConfiguration? = null, val cursor: ForwardedCursor? = null)
@Serializable data class LocalWatchReply(val feed: Feed? = null, val text: String? = null, val truncated: Boolean = false,
    val command: WatchCommand? = null, val page: ForwardedPage? = null)

fun listenOnWatchWifi(context: Context, port: Int): ServerSocket {
    val address = wifi(context).second
    return ServerSocket().apply {
        reuseAddress = true
        try { bind(InetSocketAddress(address, port), 4); soTimeout = 500 }
        catch (error: Exception) { close(); throw error }
    }
}

fun serveLocalWatch(socket: Socket, peer: LocalWatchPeer, answer: (LocalWatchRequest) -> LocalWatchReply) {
    val channel = Channel.server(socket, peer.secret(), "feed")
    val request = wireJson.decodeFromString<LocalWatchRequest>(channel.read(elapsed() + 3_000))
    channel.write(wireJson.encodeToString(answer(request)))
}

suspend fun readLocalWatch(context: Context, peer: LocalWatchPeer, request: LocalWatchRequest = LocalWatchRequest()): LocalWatchReply =
    withContext(Dispatchers.IO) {
        wifi(context).first.socketFactory.createSocket().use { socket ->
            socket.connect(InetSocketAddress(privateAddress(peer.address), LOCAL_WATCH_PORT), 2_000)
            val channel = Channel.client(socket, peer.secret(), "feed")
            channel.write(wireJson.encodeToString(request))
            wireJson.decodeFromString<LocalWatchReply>(channel.read(elapsed() + 13_000))
        }
    }

class LocalWatchPeers(context: Context, private val slot: String) {
    private val storage = context.getSharedPreferences("local_watch_peers", Context.MODE_PRIVATE)
    private val secrets = DeviceSecrets("ainotify-local-watch-v1")

    @Synchronized
    fun load(): LocalWatchPeer? {
        val stored = storage.getString(slot, null) ?: return null
        return runCatching {
            wireJson.decodeFromString<LocalWatchPeer>(secrets.unseal(stored, slot)).validate()
        }.getOrNull()
    }

    @Synchronized
    fun save(peer: LocalWatchPeer?) {
        val editor = storage.edit()
        if (peer == null) editor.remove(slot) else {
            editor.putString(slot, secrets.seal(wireJson.encodeToString(peer.validate()), slot))
        }
        check(editor.commit()) { "Could not persist the local watch binding" }
    }

}

internal class DeviceSecrets(private val alias: String) {
    fun seal(value: String, scope: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(scope.encodeToByteArray())
        return encode(cipher.iv + cipher.doFinal(value.encodeToByteArray()))
    }

    fun unseal(value: String, scope: String): String {
        val bytes = Base64.getUrlDecoder().decode(value)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOf(NONCE_BYTES)))
        cipher.updateAAD(scope.encodeToByteArray())
        return cipher.doFinal(bytes, NONCE_BYTES, bytes.size - NONCE_BYTES).decodeToString()
    }

    private fun key(): SecretKey = synchronized(DeviceSecrets::class.java) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
            generateKey()
        }
    }

}

private class Channel(private val socket: Socket, key: ByteArray, private val challenge: ByteArray, private val purpose: String, private val server: Boolean) {
    private val key = SecretKeySpec(key, "AES")
    private val input = DataInputStream(socket.getInputStream())
    private val output = DataOutputStream(socket.getOutputStream())

    fun write(text: String) {
        val bytes = text.encodeToByteArray()
        require(bytes.size in 1..(FRAME_LIMIT - 28))
        val nonce = random(NONCE_BYTES)
        val encrypted = nonce + crypt(Cipher.ENCRYPT_MODE, nonce, server).doFinal(bytes)
        output.writeInt(encrypted.size)
        output.write(encrypted)
        output.flush()
    }

    fun read(deadline: Long): String {
        val size = ByteBuffer.wrap(input.exact(socket, 4, deadline)).int
        require(size in 29..FRAME_LIMIT)
        val encrypted = input.exact(socket, size, deadline)
        val nonce = encrypted.copyOf(NONCE_BYTES)
        return crypt(Cipher.DECRYPT_MODE, nonce, !server).doFinal(encrypted, NONCE_BYTES, size - NONCE_BYTES)
            .decodeToString(throwOnInvalidSequence = true)
    }

    private fun crypt(mode: Int, nonce: ByteArray, response: Boolean) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, key, GCMParameterSpec(128, nonce))
        updateAAD("ainotify/local/v1/$purpose/" .encodeToByteArray())
        updateAAD(byteArrayOf(if (response) 1 else 0))
        updateAAD(challenge)
    }

    companion object {
        fun server(socket: Socket, key: ByteArray, purpose: String): Channel {
            val challenge = random(CHALLENGE_BYTES)
            socket.getOutputStream().write(challenge)
            return Channel(socket, key, challenge, purpose, true)
        }

        fun client(socket: Socket, key: ByteArray, purpose: String): Channel {
            val challenge = DataInputStream(socket.getInputStream()).exact(socket, CHALLENGE_BYTES, elapsed() + 2_500)
            return Channel(socket, key, challenge, purpose, false)
        }
    }
}

private fun DataInputStream.exact(socket: Socket, count: Int, deadline: Long): ByteArray =
    ByteArray(count).also { bytes ->
        var offset = 0
        while (offset < count) {
            val remaining = deadline - elapsed()
            if (remaining <= 0) throw SocketTimeoutException()
            socket.soTimeout = remaining.toInt()
            val n = read(bytes, offset, count - offset)
            if (n < 0) throw IOException("Incomplete local watch frame")
            offset += n
        }
    }

private fun privateAddress(value: String): Inet4Address? {
    val parts = value.split('.').map { it.toIntOrNull()?.takeIf { byte -> byte in 0..255 }?.toByte() }
    if (parts.size != 4 || parts.any { it == null }) return null
    return (InetAddress.getByAddress(parts.filterNotNull().toByteArray()) as Inet4Address).takeIf { it.isSiteLocalAddress }
}

@Suppress("DEPRECATION")
private fun wifi(context: Context): Pair<Network, Inet4Address> {
    val manager = context.getSystemService(ConnectivityManager::class.java)
    for (network in manager.allNetworks) {
        if (manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) continue
        val address = manager.getLinkProperties(network)?.linkAddresses.orEmpty()
            .map { it.address }.filterIsInstance<Inet4Address>().firstOrNull { it.isSiteLocalAddress }
        if (address != null) return network to address
    }
    throw IOException("No private IPv4 Wi-Fi connection")
}

private fun random(size: Int) = ByteArray(size).also(entropy::nextBytes)
private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
private fun elapsed() = System.nanoTime() / 1_000_000

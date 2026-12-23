package com.example.xraycore

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/** Capabilities for a single native listener. Keep them out of logs, telemetry and preferences. */
internal class VerificationEndpoint(val port: Int, val username: String, val password: String) {
    private val retirement = CompletableDeferred<Unit>()
    val retired: Deferred<Unit> get() = retirement

    fun retire() { retirement.complete(Unit) }

    init {
        require(port in 1..65535)
        require(username.toByteArray().size in 1..255 && password.toByteArray().size in 1..255)
    }

    fun requireReady() {
        Socket(Proxy.NO_PROXY).use { authenticate(it, 750) }
    }

    private fun authenticate(
        socket: Socket,
        timeoutMs: Int,
        dial: (InetSocketAddress, Int) -> Unit = socket::connect
    ): DataInputStream {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
        dial(InetSocketAddress(LOOPBACK, port), timeoutMs)
        val input = socket.inputBefore(deadline)
        val output = DataOutputStream(socket.getOutputStream())
        output.write(byteArrayOf(5, 1, PASSWORD_AUTH))
        if (input.readUnsignedByte() != 5 || input.readUnsignedByte() != PASSWORD_AUTH.toInt()) {
            throw IOException("Verification listener did not offer password authentication")
        }
        val user = username.toByteArray()
        val pass = password.toByteArray()
        output.writeByte(1)
        output.writeByte(user.size)
        output.write(user)
        output.writeByte(pass.size)
        output.write(pass)
        if (input.readUnsignedByte() != 1 || input.readUnsignedByte() != 0) {
            throw IOException("Verification listener rejected attempt credentials")
        }
        return input
    }

    fun connect(
        socket: Socket,
        target: InetSocketAddress,
        timeoutMs: Int,
        dial: (InetSocketAddress, Int) -> Unit
    ) {
        val previousTimeout = socket.soTimeout
        val input = authenticate(socket, timeoutMs, dial)
        val output = DataOutputStream(socket.getOutputStream())
        output.write(byteArrayOf(5, 1, 0)) // SOCKS5 CONNECT
        val address = target.address?.address
        if (address != null) {
            output.writeByte(if (address.size == 4) 1 else 4)
            output.write(address)
        } else {
            val host = target.hostString.toByteArray(Charsets.US_ASCII)
            if (host.size !in 1..255) throw IOException("Invalid verification target")
            output.writeByte(3)
            output.writeByte(host.size)
            output.write(host)
        }
        output.writeShort(target.port)
        if (input.readUnsignedByte() != 5 || input.readUnsignedByte() != 0 || input.readUnsignedByte() != 0) {
            throw IOException("Verification listener rejected CONNECT")
        }
        val length = when (input.readUnsignedByte()) {
            1 -> 4
            3 -> input.readUnsignedByte()
            4 -> 16
            else -> throw IOException("Invalid verification listener response")
        }
        input.readFully(ByteArray(length + 2))
        socket.soTimeout = previousTimeout
    }

    companion object {
        const val HOST = "127.0.0.1"
        private val LOOPBACK = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        private const val PASSWORD_AUTH: Byte = 2

        fun allocate(): VerificationEndpoint {
            val port = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
            // Xray must bind the port itself. If another listener takes it first, native startup
            // fails; the port number alone is never used as proof of ownership.
            return VerificationEndpoint(port, UUID.randomUUID().toString(), UUID.randomUUID().toString())
        }
    }
}

/**
 * One verification run owns every HTTP and DNS socket it opens. OkHttp uses NO_PROXY so its
 * socket factory (rather than the JVM's global SOCKS authenticator) handles every connection.
 */
internal class VerificationTransport private constructor(
    private val sockets: VerificationSocketFactory?,
    private val base: OkHttpClient
) : Closeable {
    constructor(endpoint: VerificationEndpoint) : this(endpoint, OkHttpClient.Builder())
    constructor(endpoint: VerificationEndpoint, builder: OkHttpClient.Builder) :
        this(VerificationSocketFactory(endpoint), builder)

    private constructor(factory: VerificationSocketFactory, builder: OkHttpClient.Builder) : this(
        factory,
        builder
            .proxy(Proxy.NO_PROXY)
            .socketFactory(factory)
            .dns(SocksProxiedDns(factory))
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .build()
    )

    /** Lets host tests use their local HTTP fixtures without running Android JNI. */
    internal constructor(testClient: OkHttpClient) : this(null, testClient)

    val usesProxiedDns: Boolean get() = sockets != null

    fun client(timeoutMs: Long): OkHttpClient = base.newBuilder()
        .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun resolve(host: String, timeoutMs: Int): Boolean =
        sockets?.let { SocksProxiedDns(it, timeoutMs).lookup(host).isNotEmpty() } == true

    override fun close() {
        sockets?.close()
        base.dispatcher.cancelAll()
        base.connectionPool.evictAll()
        base.dispatcher.executorService.shutdown()
    }
}

internal class VerificationSocketFactory(private val endpoint: VerificationEndpoint) : SocketFactory(), Closeable {
    private val lock = Any()
    private val openSockets = mutableSetOf<Socket>()
    private var closed = false

    override fun createSocket(): Socket = synchronized(lock) {
        if (closed) throw IOException("Verification transport is closed")
        ProxySocket().also(openSockets::add)
    }

    override fun createSocket(host: String, port: Int): Socket =
        open(InetSocketAddress.createUnresolved(host, port))

    override fun createSocket(host: InetAddress, port: Int): Socket =
        open(InetSocketAddress(host, port))

    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
        open(InetSocketAddress.createUnresolved(host, port), InetSocketAddress(local, localPort))

    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
        open(InetSocketAddress(host, port), InetSocketAddress(local, localPort))

    private fun open(target: InetSocketAddress, local: InetSocketAddress? = null): Socket =
        createSocket().apply {
            try {
                if (local != null) bind(local)
                connect(target)
            } catch (failure: Exception) {
                runCatching { close() }
                throw failure
            }
        }

    override fun close() {
        val owned = synchronized(lock) {
            closed = true
            openSockets.toList().also { openSockets.clear() }
        }
        owned.forEach { runCatching { it.close() } }
    }

    private inner class ProxySocket : Socket(Proxy.NO_PROXY) {
        override fun connect(address: SocketAddress) = connect(address, 0)

        override fun connect(address: SocketAddress, timeout: Int) {
            require(address is InetSocketAddress)
            try {
                endpoint.connect(this, address, if (timeout > 0) timeout else 4_000) { local, budget ->
                    super.connect(local, budget)
                }
            } catch (failure: IOException) {
                runCatching { close() }
                throw failure
            }
        }

        override fun close() {
            synchronized(lock) { openSockets.remove(this) }
            super.close()
        }
    }

}

/** A total read deadline even if a peer drips one byte per recv. */
internal fun Socket.inputBefore(deadlineNs: Long): DataInputStream =
    DataInputStream(object : FilterInputStream(getInputStream()) {
        override fun read(): Int {
            soTimeout = remainingMillis(deadlineNs)
            return super.read()
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            soTimeout = remainingMillis(deadlineNs)
            return super.read(bytes, offset, length)
        }
    })

internal fun remainingMillis(deadlineNs: Long): Int {
    val remaining = deadlineNs - System.nanoTime()
    if (remaining <= 0L) throw SocketTimeoutException("Verification socket timed out")
    return TimeUnit.NANOSECONDS.toMillis(remaining).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
}

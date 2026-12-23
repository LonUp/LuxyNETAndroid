package com.example.xraycore

import android.net.VpnService
import android.os.ParcelFileDescriptor
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory

object VpnSocketProtector {
    private val serviceRef = AtomicReference<VpnService?>(null)

    fun attach(service: VpnService) {
        serviceRef.set(service)
    }

    fun detach(service: VpnService) {
        serviceRef.compareAndSet(service, null)
    }

    fun isAttached(): Boolean = serviceRef.get() != null

    fun protect(socket: Socket): Boolean {
        val svc = serviceRef.get() ?: return true
        return try {
            svc.protect(socket)
        } catch (_: Throwable) {
            false
        }
    }

    fun protect(socket: DatagramSocket): Boolean {
        val svc = serviceRef.get() ?: return true
        return try {
            svc.protect(socket)
        } catch (_: Throwable) {
            false
        }
    }

    fun protectFd(fd: Int): Boolean {
        val svc = serviceRef.get() ?: return true
        return try {
            svc.protect(fd)
        } catch (_: Throwable) {
            false
        }
    }

    fun protectDescriptor(pfd: ParcelFileDescriptor): Boolean = protectFd(pfd.fd)

    fun createProtectedSocketFactory(): SocketFactory = object : SocketFactory() {
        override fun createSocket(): Socket {
            val socket = Socket(Proxy.NO_PROXY)
            if (protect(socket)) return socket
            socket.close()
            throw IOException("Could not protect subscription socket")
        }

        override fun createSocket(host: String, port: Int): Socket =
            connect(InetSocketAddress(host, port))

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            connect(InetSocketAddress(host, port), InetSocketAddress(localHost, localPort))

        override fun createSocket(host: InetAddress, port: Int): Socket =
            connect(InetSocketAddress(host, port))

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            connect(InetSocketAddress(address, port), InetSocketAddress(localAddress, localPort))

        private fun connect(address: InetSocketAddress, local: InetSocketAddress? = null): Socket {
            val socket = createSocket()
            try {
                if (local != null) socket.bind(local)
                socket.connect(address, 10_000)
                return socket
            } catch (failure: Exception) {
                socket.close()
                throw failure
            }
        }
    }
}

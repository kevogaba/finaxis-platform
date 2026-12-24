package com.finaxis.platform.common.documents

import com.finaxis.platform.ignoringFailure
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** A TCP relay to [host]:[target] that can go down or stop answering, as a network does. */
class InterruptibleRelay(
    private val host: String,
    private val target: Int,
) : AutoCloseable {
    /** What a connection meets. */
    enum class State {
        /** Passed on to the target. */
        UP,

        /** Closed at once. */
        DOWN,

        /** Accepted, and never answered. */
        SILENT,
    }

    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val open = ConcurrentHashMap.newKeySet<Socket>()
    private val accepted = AtomicInteger()

    /** Changing it also drops the connections already open. */
    @Volatile
    var state = State.UP
        set(value) {
            field = value
            open.forEach { ignoringFailure { it.close() } }
        }

    /** The local port. */
    val port: Int get() = server.localPort

    /** How many connections were made so far. */
    val connections: Int get() = accepted.get()

    init {
        Thread.ofVirtual().start {
            ignoringFailure { while (true) handle(server.accept()) }
        }
    }

    override fun close() {
        server.close()
        open.forEach { ignoringFailure { it.close() } }
    }

    private fun handle(client: Socket) {
        open += client
        accepted.incrementAndGet()
        when (state) {
            State.DOWN -> client.close()
            State.SILENT -> Unit
            State.UP -> connect(client)
        }
    }

    private fun connect(client: Socket) {
        val store = Socket(host, target).also(open::add)
        copy(client, store)
        copy(store, client)
    }

    private fun copy(
        from: Socket,
        to: Socket,
    ) {
        Thread.ofVirtual().start {
            ignoringFailure { from.getInputStream().transferTo(to.getOutputStream()) }
            ignoringFailure { from.close() }
            ignoringFailure { to.close() }
        }
    }
}

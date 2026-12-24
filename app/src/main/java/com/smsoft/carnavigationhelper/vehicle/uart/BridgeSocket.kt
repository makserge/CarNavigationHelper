package com.smsoft.carnavigationhelper.vehicle.uart

import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

// The app's end of the root bridge (uart-link boot script of the CM4 box), which is the only program that opens the
// serial port. It relays the '@' lines both ways, takes SYNC:0|1 from the app and passes SYNC_ABORT on. On a device
// without the bridge the connection just fails.
class BridgeSocket(private val name: String = NAME) : LineChannelFactory {
    override fun open(events: LineEvents): LineChannel = Channel(events)

    private inner class Channel(private val events: LineEvents) : LineChannel {
        private val socket = LocalSocket()
        private val out = LinkedBlockingQueue<String>(QUEUE)
        private val closed = AtomicBoolean(false)

        init {
            thread(name = "uart-bridge-rx", isDaemon = true) { run() }
        }

        private fun run() {
            try {
                socket.connect(LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT))
                thread(name = "uart-bridge-tx", isDaemon = true) { sendLoop() }
                events.onOpen()
                val input = socket.inputStream.buffered()
                val line = StringBuilder()
                while (!closed.get()) {
                    val c = input.read()
                    if (c < 0) break
                    if (c == '\n'.code) {
                        events.onLine(line.toString())
                        line.setLength(0)
                    } else if (line.length <= UartWire.MAX_LINE) { // one more than valid: then decode refuses it
                        line.append(c.toChar())
                    }
                }
            } catch (_: IOException) {
                runCatching { socket.close() } // no sender yet when the connect failed
            } finally {
                close()
                events.onClosed()
            }
        }

        private fun sendLoop() {
            try {
                while (true) {
                    val line = out.take()
                    if (line.isEmpty()) break
                    socket.outputStream.write("$line\n".toByteArray(Charsets.US_ASCII))
                }
            } catch (_: IOException) {
            } finally {
                // Shutdown wakes the blocked reader (closing the descriptor alone does not)
                runCatching { socket.shutdownInput() }
                runCatching { socket.shutdownOutput() }
                runCatching { socket.close() }
            }
        }

        override fun send(line: String) {
            if (!closed.get()) out.offer(line)
        }

        // What was sent before still goes out; the empty line ends the sender, which closes the socket
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            if (!out.offer("")) {
                out.clear()
                out.offer("")
            }
        }
    }

    companion object {
        const val NAME = "carnav-uart"
        private const val QUEUE = 64
    }
}

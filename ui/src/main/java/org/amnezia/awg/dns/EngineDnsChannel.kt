/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.dns

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import org.amnezia.awg.Application
import org.amnezia.awg.GoBackend
import org.amnezia.awg.dns.proxy.DnsPacketChannel
import java.io.IOException

/** The app's end of the engine's DNS hook (`tunnel/tools/libwg-go/dnshook`), for the life of the process. */
class EngineDnsChannel private constructor(private val socket: ParcelFileDescriptor) : DnsPacketChannel {
    override fun receive(buffer: ByteArray): Int = call { Os.read(socket.fileDescriptor, buffer, 0, buffer.size) }

    override fun send(packet: ByteArray) {
        call { Os.write(socket.fileDescriptor, packet, 0, packet.size) }
    }

    private inline fun call(block: () -> Int): Int = try {
        block()
    } catch (e: ErrnoException) {
        throw IOException(e)
    }

    companion object {
        /** Waits for the engine library, which the backend loads. */
        suspend fun open(): DnsPacketChannel {
            Application.getBackend()
            val descriptor = GoBackend.awgDnsSocket()
            if (descriptor < 0) throw IOException("no DNS socket")
            return EngineDnsChannel(ParcelFileDescriptor.adoptFd(descriptor))
        }
    }
}

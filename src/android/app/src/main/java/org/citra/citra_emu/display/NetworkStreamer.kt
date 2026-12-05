// Copyright Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv2 or any later version
// Refer to the license.txt file included.

package org.citra.citra_emu.display

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.ImageReader
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import org.citra.citra_emu.NativeLibrary
import org.citra.citra_emu.activities.EmulationActivity
import org.citra.citra_emu.features.settings.model.BooleanSetting
import org.citra.citra_emu.features.settings.model.CitraSettings
import org.citra.citra_emu.features.settings.model.IntSetting
import org.citra.citra_emu.utils.Log
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32

/**
 * Streams the emulated 3DS bottom screen as length-prefixed JPEG frames (320x240)
 * over TCP for lightweight receivers such as ESP32-S3 (ES3C28P), while receiving normalized touch events back
 * over the same TCP socket.
 *
 * Wire protocol:
 *  - Server -> Client (video frame):
 *      [0xAA, 0x55] + 4-byte big-endian uint32 length + JPEG payload
 *  - Client -> Server (flow-control ACK):
 *      [0xAC] (1 byte)
 *  - Client -> Server (touch event):
 *      [0xBB] + 1-byte action (0=down, 1=move, 2=up) + 2 big-endian floats normX, normY in [0, 1]
 */
class NetworkStreamer(private val context: Context) {
    companion object {
        private const val SERVICE_TYPE = "_azahar._tcp."
        private const val PORT = 27500
        private const val UDP_DISCOVERY_PORT = 27501
        private const val WIDTH = 320
        private const val HEIGHT = 240
        private const val JPEG_QUALITY_DEFAULT = 55
        private const val JPEG_QUALITY_MIN = 35
        private const val JPEG_QUALITY_MAX = 65
        private const val MAX_IN_FLIGHT = 3
        private const val ACK_TIMEOUT_MS = 8000L

        private const val FRAME_MAGIC_0 = 0xAA
        private const val FRAME_MAGIC_1 = 0x55
        private const val OPCODE_ACK = 0xAC
        private const val OPCODE_TOUCH = 0xBB
    }

    private var imageReader: ImageReader? = null
    private var readerThread: HandlerThread? = null
    private var serverSocket: ServerSocket? = null
    private var clientSocket: Socket? = null
    private var serverThread: Thread? = null
    private var beaconThread: Thread? = null
    @Volatile
    private var jpegQuality: Int = JPEG_QUALITY_DEFAULT
    private var multicastLock: WifiManager.MulticastLock? = null
    private var previousAspectRatio: Int = 0
    private var previousSecondaryLayout: Int = 0
    private var previousSecondaryEnabled: Boolean = false
    private var settingsSnapshotValid = false
    private var ownsSecondarySurface = false
    private var secondaryUpdatesSuppressed = false
    private val nsdManager by lazy {
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    }

    private val inFlight = AtomicInteger(0)
    @Volatile
    private var lastSendTimeMs: Long = 0L
    @Volatile
    private var lastFrameCrc: Long = -1L
    @Volatile
    private var lastJpeg: ByteArray? = null

    private val frameBytes = ByteArray(WIDTH * HEIGHT * 4)
    private val frameByteBuffer = ByteBuffer.wrap(frameBytes)
    private val frameBitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
    private val jpegOut = ByteArrayOutputStream(32 * 1024)
    private val crc32 = CRC32()

    @Volatile
    private var running = false
    @Volatile
    private var streamGeneration = 0

    val isRunning: Boolean
        get() = running

    /** Returns local LAN IPv4:port string for fixed-IP clients such as ES3C28P. */
    fun getLocalEndpoint(): String {
        val ip = try {
            NetworkInterface.getNetworkInterfaces()?.toList()
                ?.filter { it.isUp && !it.isLoopback }
                ?.flatMap { it.inetAddresses.toList() }
                ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
                ?.hostAddress
        } catch (_: Exception) {
            null
        }
        return if (ip != null) "$ip:$PORT" else "port $PORT"
    }

    /** Starts framed-JPEG streaming + mDNS advertising. Safe to call again after [stop]. */
    @Synchronized
    fun start() {
        if (running) return
        streamGeneration++
        val generation = streamGeneration
        running = true
        try {
            inFlight.set(0)
            jpegQuality = JPEG_QUALITY_DEFAULT
            lastFrameCrc = -1L
            lastJpeg = null

            // Snapshot user settings before temporarily taking over the secondary surface.
            previousAspectRatio = CitraSettings.activeSettings.get(IntSetting.ASPECT_RATIO)
            previousSecondaryLayout =
                CitraSettings.activeSettings.get(IntSetting.SECONDARY_DISPLAY_LAYOUT)
            previousSecondaryEnabled =
                CitraSettings.activeSettings.get(BooleanSetting.ENABLE_SECONDARY_DISPLAY)
            settingsSnapshotValid = true
            CitraSettings.activeSettings.setByCurrentState(
                IntSetting.SECONDARY_DISPLAY_LAYOUT,
                SecondaryDisplayLayout.BOTTOM_SCREEN.int
            )
            CitraSettings.activeSettings.setByCurrentState(
                BooleanSetting.ENABLE_SECONDARY_DISPLAY,
                true
            )
            CitraSettings.activeSettings.setByCurrentState(IntSetting.ASPECT_RATIO, 0)
            NativeLibrary.setNetworkStreamSecondaryDisplayLayout(
                SecondaryDisplayLayout.BOTTOM_SCREEN.int,
                0,
                NativeLibrary.isPortraitMode()
            )

            val thread = HandlerThread("AzaharStream-JPEG").apply { start() }
            readerThread = thread
            val handler = Handler(thread.looper)

            val reader = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 3)
            reader.setOnImageAvailableListener({ r -> onImageAvailable(r, generation) }, handler)
            imageReader = reader

            val secondaryDisplayManager = (context as? EmulationActivity)?.secondaryDisplayManager
            secondaryDisplayManager?.suppressUpdates = true
            secondaryUpdatesSuppressed = secondaryDisplayManager != null
            secondaryDisplayManager?.releasePresentation()

            NativeLibrary.secondarySurfaceChanged(reader.surface)
            ownsSecondarySurface = true

            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wifi.createMulticastLock("azahar-stream").apply {
                setReferenceCounted(true)
                acquire()
            }
            registerService()

            serverThread = Thread({ acceptLoop() }, "AzaharStream-Accept").apply { start() }
            beaconThread = Thread({ beaconLoop() }, "AzaharStream-Beacon").apply { start() }
        } catch (e: Exception) {
            Log.error("NetworkStreamer: start failed: ${e.message}")
            // Roll back settings/surface and any partially acquired resources.
            stop()
        }
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        streamGeneration++ // invalidate any callback already queued on the ImageReader thread

        unregisterService()
        try {
            multicastLock?.release()
        } catch (_: Exception) {
        }
        multicastLock = null

        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        try {
            clientSocket?.close()
        } catch (_: Exception) {
        }
        serverThread?.interrupt()
        serverThread = null
        beaconThread?.interrupt()
        beaconThread = null
        serverSocket = null
        clientSocket = null
        lastJpeg = null

        if (ownsSecondarySurface) {
            try {
                NativeLibrary.secondarySurfaceDestroyed()
            } catch (_: Exception) {
            }
            ownsSecondarySurface = false
        }

        try {
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        val oldReaderThread = readerThread
        try {
            oldReaderThread?.quitSafely()
            if (oldReaderThread != null && Thread.currentThread() !== oldReaderThread) {
                oldReaderThread.join(500)
            }
        } catch (_: Exception) {
        }
        readerThread = null

        if (settingsSnapshotValid) {
            CitraSettings.activeSettings.setByCurrentState(
                IntSetting.ASPECT_RATIO,
                previousAspectRatio
            )
            CitraSettings.activeSettings.setByCurrentState(
                IntSetting.SECONDARY_DISPLAY_LAYOUT,
                previousSecondaryLayout
            )
            CitraSettings.activeSettings.setByCurrentState(
                BooleanSetting.ENABLE_SECONDARY_DISPLAY,
                previousSecondaryEnabled
            )
            settingsSnapshotValid = false
            try {
                NativeLibrary.setNetworkStreamSecondaryDisplayLayout(
                    previousSecondaryLayout,
                    previousAspectRatio,
                    NativeLibrary.isPortraitMode()
                )
            } catch (_: Exception) {
            }
        }

        val secondaryDisplayManager = (context as? EmulationActivity)?.secondaryDisplayManager
        if (secondaryUpdatesSuppressed) {
            secondaryDisplayManager?.suppressUpdates = false
            secondaryUpdatesSuppressed = false
            secondaryDisplayManager?.updateDisplay()
        }
    }

    private fun onImageAvailable(reader: ImageReader, generation: Int) {
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return

        try {
            if (!running || generation != streamGeneration || reader !== imageReader) return
            val socket = clientSocket ?: return

            val now = System.currentTimeMillis()
            if (inFlight.get() >= MAX_IN_FLIGHT) {
                if (now - lastSendTimeMs < ACK_TIMEOUT_MS) {
                    return
                }
                // Do not reset the counter and continue on the same TCP stream:
                // delayed ACKs for old frames would then be mistaken for new ones.
                // Reconnect resets protocol state and avoids unbounded stale ACK debt.
                try {
                    socket.close()
                } catch (_: Exception) {
                }
                if (clientSocket === socket) {
                    clientSocket = null
                    inFlight.set(0)
                }
                return
            }

            val plane = image.planes[0]
            val srcBuffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowBytes = WIDTH * pixelStride

            if (rowStride == rowBytes) {
                srcBuffer.position(0)
                srcBuffer.get(frameBytes, 0, frameBytes.size)
            } else {
                var dstOffset = 0
                for (row in 0 until HEIGHT) {
                    srcBuffer.position(row * rowStride)
                    srcBuffer.get(frameBytes, dstOffset, rowBytes)
                    dstOffset += rowBytes
                }
            }

            // Skip identical static frames to save Wi-Fi bandwidth and ESP32 CPU
            crc32.reset()
            crc32.update(frameBytes)
            val crc = crc32.value
            if (crc == lastFrameCrc) return
            lastFrameCrc = crc

            frameByteBuffer.rewind()
            frameBitmap.copyPixelsFromBuffer(frameByteBuffer)

            jpegOut.reset()
            frameBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, jpegOut)
            val jpegBytes = jpegOut.toByteArray()
            lastJpeg = jpegBytes

            inFlight.incrementAndGet()
            lastSendTimeMs = now
            sendFrame(socket, jpegBytes)
        } catch (_: Exception) {
        } finally {
            image.close()
        }
    }

    private var registrationListener: NsdManager.RegistrationListener? = null

    private fun registerService() {
        val info = NsdServiceInfo().apply {
            serviceName = "Azahar-${Build.MODEL}".take(63)
            serviceType = SERVICE_TYPE
            port = PORT
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(nsdServiceInfo: NsdServiceInfo) {
                Log.info("NetworkStreamer: service registered as ${nsdServiceInfo.serviceName}")
            }

            override fun onRegistrationFailed(nsdServiceInfo: NsdServiceInfo, errorCode: Int) {
                Log.error("NetworkStreamer: NSD registration failed ($errorCode)")
            }

            override fun onServiceUnregistered(nsdServiceInfo: NsdServiceInfo) {}
            override fun onUnregistrationFailed(nsdServiceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        registrationListener = listener
        nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    private fun unregisterService() {
        val listener = registrationListener ?: return
        registrationListener = null
        try {
            nsdManager.unregisterService(listener)
        } catch (_: Exception) {
        }
    }

    private fun beaconLoop() {
        val payload = "AZAHAR:$PORT".toByteArray(Charsets.UTF_8)
        var udp: DatagramSocket? = null
        try {
            udp = DatagramSocket().apply { broadcast = true }
            val globalBcast = InetAddress.getByName("255.255.255.255")
            while (running) {
                try {
                    udp.send(DatagramPacket(payload, payload.size, globalBcast, UDP_DISCOVERY_PORT))
                    NetworkInterface.getNetworkInterfaces()?.toList()
                        ?.filter { it.isUp && !it.isLoopback }
                        ?.flatMap { it.interfaceAddresses }
                        ?.mapNotNull { it.broadcast }
                        ?.forEach { bcast ->
                            try {
                                udp.send(DatagramPacket(payload, payload.size, bcast, UDP_DISCOVERY_PORT))
                            } catch (_: Exception) {
                            }
                        }
                } catch (_: Exception) {
                }
                Thread.sleep(1000L)
            }
        } catch (_: InterruptedException) {
        } catch (_: Exception) {
        } finally {
            try {
                udp?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun acceptLoop() {
        try {
            val server = ServerSocket(PORT)
            synchronized(this) {
                if (!running) {
                    server.close()
                    return
                }
                serverSocket = server
            }
            while (running) {
                val socket = server.accept()
                socket.tcpNoDelay = true
                synchronized(this) {
                    if (!running) {
                        socket.close()
                        return
                    }
                    Log.info("NetworkStreamer: ES3C28P viewer connected from ${socket.inetAddress}")
                    try {
                        clientSocket?.close()
                    } catch (_: Exception) {
                    }
                    clientSocket = socket
                    inFlight.set(0)
                    lastFrameCrc = -1L
                }

                lastJpeg?.let {
                    inFlight.incrementAndGet()
                    lastSendTimeMs = System.currentTimeMillis()
                    sendFrame(socket, it)
                }
                Thread({ receiveLoop(socket) }, "AzaharStream-Recv").apply { start() }
            }
        } catch (_: Exception) {
            // Expected when stop() closes the socket.
        }
    }

    /**
     * Reads ACK bytes and touch events sent back from the receiver over the same TCP socket.
     * - 0xAC: frame ACK (decrements in-flight counter)
     * - 0xBB + action (0=down, 1=move, 2=up) + normX (float BE) + normY (float BE)
     */
    private fun receiveLoop(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        try {
            while (running && clientSocket === socket) {
                val opcode = input.readUnsignedByte()
                if (!running || clientSocket !== socket) return
                when (opcode) {
                    OPCODE_ACK -> {
                        inFlight.updateAndGet { current -> maxOf(0, current - 1) }
                        val rttMs = System.currentTimeMillis() - lastSendTimeMs
                        if (rttMs > 180L) {
                            jpegQuality = maxOf(JPEG_QUALITY_MIN, jpegQuality - 5)
                        } else if (rttMs < 70L) {
                            jpegQuality = minOf(JPEG_QUALITY_MAX, jpegQuality + 2)
                        }
                    }
                    OPCODE_TOUCH -> {
                        val action = input.readUnsignedByte()
                        val normX = input.readFloat().coerceIn(0f, 1f)
                        val normY = input.readFloat().coerceIn(0f, 1f)
                        val x = normX * (WIDTH - 1)
                        val y = normY * (HEIGHT - 1)
                        when (action) {
                            0 -> NativeLibrary.onSecondaryTouchEvent(x, y, true)
                            1 -> NativeLibrary.onSecondaryTouchMoved(x, y)
                            2 -> NativeLibrary.onSecondaryTouchEvent(0f, 0f, false)
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Expected once this client disconnects or a new one replaces it.
        }
    }

    @Synchronized
    private fun sendFrame(socket: Socket, jpegBytes: ByteArray) {
        if (socket.isClosed) return
        try {
            val len = jpegBytes.size
            val packet = ByteArray(6 + len)
            packet[0] = FRAME_MAGIC_0.toByte()
            packet[1] = FRAME_MAGIC_1.toByte()
            packet[2] = ((len ushr 24) and 0xFF).toByte()
            packet[3] = ((len ushr 16) and 0xFF).toByte()
            packet[4] = ((len ushr 8) and 0xFF).toByte()
            packet[5] = (len and 0xFF).toByte()
            System.arraycopy(jpegBytes, 0, packet, 6, len)
            val out = socket.getOutputStream()
            out.write(packet)
            out.flush()
        } catch (_: Exception) {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            if (clientSocket === socket) {
                clientSocket = null
                inFlight.set(0)
            }
        }
    }
}

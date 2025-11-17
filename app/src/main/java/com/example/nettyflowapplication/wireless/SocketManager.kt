package com.example.nettyflowapplication.wireless

import android.content.Context
import android.content.Context.WIFI_SERVICE
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Environment
import android.provider.OpenableColumns
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.math.min

class SocketManager(
    private val context: Context,
    private val onMessage: (String) -> Unit,
    private val onProgressUpdate: (Int, String) -> Unit,
    private val onConnectionChanged: (Boolean) -> Unit,
    private val onLogMessage: (String) -> Unit
) {
    private val UDP_PORT = 8888
    private val TCP_PORT = 9999
    private var tcpSocket: Socket? = null
    private var serverSocket: ServerSocket? = null
    private var dataIn: DataInputStream? = null
    private var dataOut: DataOutputStream? = null

    companion object {
        private const val TAG = "SocketManager"
        private const val MAX_DATA_SIZE = 150 * 1024
    }

    private fun getBroadcastAddress(): InetAddress {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
        val dhcp = wifi.dhcpInfo
        val broadcast = (dhcp.ipAddress and dhcp.netmask) or dhcp.netmask.inv()
        val quads = ByteArray(4)
        for (k in 0..3) quads[k] = (broadcast shr k * 8).toByte()
        return InetAddress.getByAddress(quads)
    }

    suspend fun startHost() = withContext(Dispatchers.IO) {
        try {
            onLogMessage("[Socket] Starting host...")
            val ip = getLocalIpAddress()

            // UDP discovery: listen and respond before opening TCP
            DatagramSocket(UDP_PORT, InetAddress.getByName("0.0.0.0")).use { udpSocket ->
                udpSocket.broadcast = true
                onLogMessage("[Socket] UDP listening on $UDP_PORT for ANDROID_DISCOVERY_REQUEST...")

                val buf = ByteArray(1024)
                val packet = DatagramPacket(buf, buf.size)
                try {
                    udpSocket.receive(packet)
                    val msg = String(packet.data, 0, packet.length)
                    onLogMessage("[Socket] UDP received: '$msg' from ${packet.address.hostAddress}")
                    if (msg == "ANDROID_DISCOVERY_REQUEST") {
                        val response = "PC_IP_RESPONSE:$ip".toByteArray()
                        val reply = DatagramPacket(response, response.size, packet.address, packet.port)
                        udpSocket.send(reply)
                        onLogMessage("[Socket] UDP replied with IP to ${packet.address.hostAddress}")
                    }
                } catch (_: Exception) { /* ignore one-shot UDP errors */ }
            }

            serverSocket = ServerSocket(TCP_PORT)
            onLogMessage("[Socket] TCP server listening at $ip:$TCP_PORT. Waiting for guest...")
            tcpSocket = serverSocket?.accept()
            onLogMessage("[Socket] Guest connected: ${tcpSocket?.inetAddress?.hostAddress}")
            setupStreams()
        } catch (e: Exception) {
            onLogMessage("[Socket] Error starting host: ${e.message}")
            closeConnection()
        }
    }

    suspend fun startGuest() = withContext(Dispatchers.IO) {
        val ip = getLocalIpAddress()
        onLogMessage("[Socket] Starting client ip: $ip...")
        onLogMessage("[Socket] Searching for host via UDP...")
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                val sendData = "ANDROID_DISCOVERY_REQUEST".toByteArray()
                val sendPacket = DatagramPacket(sendData, sendData.size, getBroadcastAddress(), UDP_PORT)

                val receiveData = ByteArray(1024)
                val receivePacket = DatagramPacket(receiveData, receiveData.size)
                socket.soTimeout = 5000 // 5 seconds timeout per attempt

                var hostIp: String? = null
                for (attempt in 1..5) {
                    socket.send(sendPacket)
                    onLogMessage("[Socket] Broadcast discovery attempt $attempt/5...")
                    try {
                        socket.receive(receivePacket)
                        val resp = String(receivePacket.data, 0, receivePacket.length)
                        if (resp.startsWith("PC_IP_RESPONSE:")) {
                            hostIp = resp.substringAfter("PC_IP_RESPONSE:")
                            onLogMessage("[Socket] Host found at $hostIp (attempt $attempt). Connecting...")
                            break
                        } else {
                            onLogMessage("[Socket] Ignored non-response: '$resp'")
                        }
                    } catch (_: IOException) {
                        onLogMessage("[Socket] No response, will retry in 5s...")
                        try { Thread.sleep(5000) } catch (_: InterruptedException) { }
                    }
                }

                if (hostIp == null) {
                    onLogMessage("[Socket] Host not found after 5 attempts.")
                    return@withContext
                }

                tcpSocket = Socket(hostIp, TCP_PORT)
                setupStreams()
            }
        } catch (e: Exception) {
            onLogMessage("[Socket] Error finding or connecting to host: ${e.message}")
            closeConnection()
        }
    }

    suspend fun connectToIp(hostIp: String, port: Int) = withContext(Dispatchers.IO) {
        try {
            tcpSocket = Socket(hostIp, port)
            setupStreams()
        } catch (e: Exception) {
            onLogMessage("[Socket] Failed to connect to $hostIp:$port. Error: ${e.message}")
            closeConnection()
        }
    }

    suspend fun connectToPc() = withContext(Dispatchers.IO) {
        onLogMessage("[Socket] Searching for PC on the network...")
        try {
            DatagramSocket().use { udpSocket ->
                udpSocket.broadcast = true
                val broadcastAddr = getBroadcastAddress()

                val message = "ANDROID_DISCOVERY_REQUEST".toByteArray()
                val requestPacket = DatagramPacket(message, message.size, broadcastAddr, UDP_PORT)
                val buf = ByteArray(1024)
                val responsePacket = DatagramPacket(buf, buf.size)
                udpSocket.soTimeout = 5000

                var pcIp: String? = null
                for (attempt in 1..5) {
                    udpSocket.send(requestPacket)
                    onLogMessage("[Socket] Sent discovery request ($attempt/5)...")
                    try {
                        udpSocket.receive(responsePacket)
                        val responseMsg = String(responsePacket.data, 0, responsePacket.length)
                        if (responseMsg.startsWith("PC_IP_RESPONSE:")) {
                            pcIp = responseMsg.substringAfter("PC_IP_RESPONSE:")
                            onLogMessage("[Socket] PC found at: $pcIp (attempt $attempt)")
                            break
                        } else {
                            onLogMessage("[Socket] Ignored non-response: '$responseMsg'")
                        }
                    } catch (_: IOException) {
                        onLogMessage("[Socket] No response, will retry in 5s...")
                        try { Thread.sleep(5000) } catch (_: InterruptedException) { }
                    }
                }

                if (pcIp == null) {
                    onLogMessage("[Socket] No PC found after 5 attempts.")
                    return@withContext
                }

                tcpSocket = Socket(pcIp, TCP_PORT)
                setupStreams()
                onLogMessage("[Socket] Connected to PC at $pcIp")
            }
        } catch (e: Exception) {
            onLogMessage("[Socket] Error connecting to PC: ${e.message}")
            closeConnection()
        }
    }

    private suspend fun setupStreams() = withContext(Dispatchers.IO) {
        if (tcpSocket != null) {
            dataIn = DataInputStream(tcpSocket!!.getInputStream())
            dataOut = DataOutputStream(tcpSocket!!.getOutputStream())
            onConnectionChanged(true)
            onLogMessage("[Socket] Connection Established.")
            listenForMessages()
        }
    }

    private suspend fun listenForMessages() = withContext(Dispatchers.IO) {
        while (coroutineContext.isActive && tcpSocket?.isConnected == true) {
            try {
                val messageType = dataIn?.readUTF()
                when (messageType) {
                    "TEXT" -> {
                        val text = dataIn?.readUTF()
                        onMessage("[Socket Peer]: $text")
                    }
                    "FILE" -> {
                        val fileName = dataIn!!.readUTF()
                        val fileSize = dataIn!!.readLong()
                        onLogMessage("[Socket] Receiving file: $fileName")

                        val file = File(
                            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                            "received_$fileName"
                        )
                        val startTime = System.currentTimeMillis()
                        var lastUpdate = startTime
                        var lastReceivedBytes = 0L
                        FileOutputStream(file).use { fileOut ->
                            val buffer = ByteArray(MAX_DATA_SIZE)
                            var bytesRead: Int
                            var totalBytesRead = 0L
                            while (totalBytesRead < fileSize) {
                                bytesRead = dataIn!!.read(buffer, 0, min(buffer.size.toLong(), fileSize - totalBytesRead).toInt())
                                if (bytesRead == -1) break
                                fileOut.write(buffer, 0, bytesRead)
                                totalBytesRead += bytesRead
                                val progress = ((totalBytesRead * 100) / fileSize).toInt()

                                val now = System.currentTimeMillis()
                                if (now - lastUpdate >= 1000) {
                                    val speed = (totalBytesRead - lastReceivedBytes) / 1024.0 /1024.0 / ((now - lastUpdate) / 1000.0)
                                    val result = String.format("Receiving... %d%%, Speed: %.2f MB/s", progress, speed)
                                    onProgressUpdate(progress, result)
                                    lastUpdate = now
                                    lastReceivedBytes = totalBytesRead
                                }
                            }
                        }
                        val durationSec = ((System.currentTimeMillis() - startTime).coerceAtLeast(1)).toDouble() / 1000.0
                        val avgMbps = (fileSize / durationSec) / (1024.0 * 1024.0)
                        onLogMessage("[Socket Peer]: File received successfully: $fileName. Avg: %.2f MB/s".format(avgMbps))
                        onProgressUpdate(0, "")
                    }
                }
            } catch (e: IOException) {
                onLogMessage("[Socket] Connection lost: ${e.message}")
                closeConnection()
                break
            }
        }
    }

    suspend fun sendTextMessage(message: String) = withContext(Dispatchers.IO) {
        try {
            dataOut?.writeUTF("TEXT")
            dataOut?.writeUTF(message)
            dataOut?.flush()
            onMessage("[Socket You]: $message")
        } catch (e: Exception) {
            onLogMessage("[Socket] Error sending text: ${e.message}")
        }
    }

    suspend fun sendFile(uri: Uri) = withContext(Dispatchers.IO) {
        val (fileName, fileSize) = getFileInfo(uri) ?: run {
            onLogMessage("[Socket] Could not get file info from Uri.")
            return@withContext
        }

        try {
            onLogMessage("[Socket You]: Sending file $fileName...")
            val startTime = System.currentTimeMillis()
            dataOut?.writeUTF("FILE")
            dataOut?.writeUTF(fileName)
            dataOut?.writeLong(fileSize)

            context.contentResolver.openInputStream(uri)?.use { fileIn ->
                val buffer = ByteArray(MAX_DATA_SIZE)
                var bytesRead: Int
                var totalBytesSent = 0L
                var lastUpdate = System.currentTimeMillis()
                var lastBytes = 0L
                while (fileIn.read(buffer).also { bytesRead = it } != -1) {
                    dataOut?.write(buffer, 0, bytesRead)
                    totalBytesSent += bytesRead
                    val progress = ((totalBytesSent * 100) / fileSize).toInt()
                    val now = System.currentTimeMillis()
                    if (now - lastUpdate >= 1000) {
                        val speedMb = (totalBytesSent - lastBytes) / 1024.0 /1024.0 / ((now - lastUpdate) / 1000.0)
                        val result = String.format("Sending... %d%%, Speed: %.2f MB/s", progress, speedMb)
                        onProgressUpdate(progress, result)
                        lastUpdate = now
                        lastBytes = totalBytesSent
                    }
                }
            }
            dataOut?.flush()
            val durationSec = ((System.currentTimeMillis() - startTime).coerceAtLeast(1)).toDouble() / 1000.0
            val avgMbps = (fileSize / durationSec) / (1024.0 * 1024.0)
            onLogMessage("[Socket You]: File sent successfully: $fileName. Avg: %.2f MB/s".format(avgMbps))
        } catch (e: Exception) {
            onLogMessage("[Socket] Error sending file: ${e.message}")
        } finally {
            onProgressUpdate(0, "")
        }
    }

    private fun getFileInfo(uri: Uri): Pair<String, Long>? {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                val fileName = cursor.getString(nameIndex)
                val fileSize = cursor.getLong(sizeIndex)
                return fileName to fileSize
            }
        }
        return null
    }

    private fun getLocalIpAddress(): String {
        return try {
            val wifi = context.getSystemService(WIFI_SERVICE) as WifiManager
            val ipInt = wifi.connectionInfo.ipAddress
            if (ipInt == 0) "0.0.0.0"
            else InetAddress.getByAddress(
                byteArrayOf(
                    (ipInt and 0xFF).toByte(),
                    (ipInt shr 8 and 0xFF).toByte(),
                    (ipInt shr 16 and 0xFF).toByte(),
                    (ipInt shr 24 and 0xFF).toByte()
                )
            ).hostAddress
        } catch (e: Exception) {
            "0.0.0.0"
        }
    }

    fun closeConnection() {
        try {
            dataIn?.close()
            dataOut?.close()
            tcpSocket?.close()
            serverSocket?.close()
        } catch (e: Exception) {
            Log.e(TAG, "Error closing connection", e)
        } finally {
            onConnectionChanged(false)
        }
    }

    fun onCleared() {
        closeConnection()
    }
}

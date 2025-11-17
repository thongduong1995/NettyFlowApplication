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

class Socket2(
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
            val ip = getLocalIpAddress()
            onLogMessage("[Socket] Starting host... IP: $ip")

            // 1) Lắng nghe UDP để trả lời discovery trước khi mở TCP
            DatagramSocket(UDP_PORT, InetAddress.getByName("0.0.0.0")).use { udpSocket ->
                udpSocket.broadcast = true
                onLogMessage("[Socket] UDP listening on $UDP_PORT for ANDROID_DISCOVERY_REQUEST...")

                val buf = ByteArray(1024)
                val packet = DatagramPacket(buf, buf.size)
                udpSocket.receive(packet)
                val msg = String(packet.data, 0, packet.length)
                onLogMessage("[Socket] UDP received: '$msg' from ${packet.address.hostAddress}")
                if (msg == "ANDROID_DISCOVERY_REQUEST") {
                    val response = "PC_IP_RESPONSE:$ip".toByteArray()
                    val reply = DatagramPacket(response, response.size, packet.address, packet.port)
                    udpSocket.send(reply)
                    onLogMessage("[Socket] UDP replied with IP to ${packet.address.hostAddress}")
                }
            }

            // 2) Mở TCP server và chờ client kết nối
            serverSocket = ServerSocket(TCP_PORT)
            onLogMessage("[Socket] TCP server listening at $ip:$TCP_PORT ...")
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
        onLogMessage("[Socket] Searching for server via UDP...")
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                val sendData = "ANDROID_DISCOVERY_REQUEST".toByteArray()
                val sendPacket = DatagramPacket(sendData, sendData.size, getBroadcastAddress(), UDP_PORT)
                socket.send(sendPacket)

                val receiveData = ByteArray(1024)
                val receivePacket = DatagramPacket(receiveData, receiveData.size)
                socket.soTimeout = 5000 // 5 seconds timeout

                var hostIp: String? = null
                val ipv4Regex = Regex("\\b\\d{1,3}(\\.\\d{1,3}){3}\\b")
                while (hostIp == null) {
                    socket.receive(receivePacket)
                    val raw = String(receivePacket.data, 0, receivePacket.length).trim()
                    if (!raw.startsWith("PC_IP_RESPONSE:")) {
                        onLogMessage("[Socket] Ignored non-response: '$raw'")
                        continue
                    }
                    val payload = raw.substringAfter("PC_IP_RESPONSE:").trim()
                    val match = ipv4Regex.find(payload)
                    val candidate = match?.value
                    if (candidate == null) {
                        onLogMessage("[Socket] Invalid response (no IPv4): '$raw'")
                        continue
                    }
                    // Validate octets <= 255
                    val valid = candidate.split('.')
                        .mapNotNull { it.toIntOrNull() }
                        .size == 4 && candidate.split('.').all { part ->
                        part.toIntOrNull()?.let { it in 0..255 } == true
                    }
                    if (!valid) {
                        onLogMessage("[Socket] Invalid IPv4 parsed: '$candidate' from '$raw'")
                        continue
                    }
                    hostIp = candidate
                }

                onLogMessage("[Socket] Host found at $hostIp. Connecting...")
                tcpSocket = try { Socket(hostIp, TCP_PORT) } catch (e: Exception) {
                    onLogMessage("[Socket] Connect failed to '$hostIp': ${e.message}")
                    throw e
                }
                setupStreams()
            }
        } catch (e: Exception) {
            onLogMessage("[Socket] Error finding or connecting to host: ${e.message}")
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
                        onLogMessage("[Socket] Receiving file: $fileName ($fileSize bytes)")

                        val file = File(
                            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS),
                            "received_$fileName"
                        )
                        val startTime = System.currentTimeMillis()
                        var lastTick = startTime
                        var lastBytes = 0L
                        FileOutputStream(file).use { fileOut ->
                            val buffer = ByteArray(150 * 1024)
                            var bytesRead: Int
                            var totalBytesRead = 0L
                            while (totalBytesRead < fileSize) {
                                bytesRead = dataIn!!.read(buffer, 0, min(buffer.size.toLong(), fileSize - totalBytesRead).toInt())
                                if (bytesRead == -1) break
                                fileOut.write(buffer, 0, bytesRead)
                                totalBytesRead += bytesRead
                                val progress = ((totalBytesRead * 100) / fileSize).toInt()

                                val now = System.currentTimeMillis()
                                if (now - lastTick >= 1000) {
                                    val deltaBytes = totalBytesRead - lastBytes
                                    val speedMb = (deltaBytes.toDouble() / (now - lastTick)) * 1000.0 / (1024.0 * 1024.0)
                                    onProgressUpdate(progress, "Receiving... $progress% (%.2f MB/s)".format(speedMb))
                                    lastTick = now
                                    lastBytes = totalBytesRead
                                } else {
                                    onProgressUpdate(progress, "Receiving... $progress%")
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
                val buffer = ByteArray(150 * 1024)
                var bytesRead: Int
                var totalBytesSent = 0L
                var lastTick = startTime
                var lastBytes = 0L
                while (fileIn.read(buffer).also { bytesRead = it } != -1) {
                    dataOut?.write(buffer, 0, bytesRead)
                    totalBytesSent += bytesRead
                    val progress = ((totalBytesSent * 100) / fileSize).toInt()
                    val now = System.currentTimeMillis()
                    if (now - lastTick >= 1000) {
                        val deltaBytes = totalBytesSent - lastBytes
                        val speedMb = (deltaBytes.toDouble() / (now - lastTick)) * 1000.0 / (1024.0 * 1024.0)
                        onProgressUpdate(progress, "Sending... $progress% (%.2f MB/s)".format(speedMb))
                        lastTick = now
                        lastBytes = totalBytesSent
                    } else {
                        onProgressUpdate(progress, "Sending... $progress%")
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

    fun onCleared() {
        closeConnection()
    }
}

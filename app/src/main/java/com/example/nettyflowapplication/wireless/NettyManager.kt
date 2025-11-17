package com.example.nettyflowapplication.wireless

import android.content.Context
import android.os.Environment
import android.util.Log
import io.netty.bootstrap.Bootstrap
import io.netty.bootstrap.ServerBootstrap
import io.netty.buffer.Unpooled
import io.netty.channel.*
import io.netty.channel.nio.NioEventLoopGroup
import io.netty.channel.socket.DatagramPacket
import io.netty.channel.socket.SocketChannel
import io.netty.channel.socket.nio.NioDatagramChannel
import io.netty.channel.socket.nio.NioServerSocketChannel
import io.netty.channel.socket.nio.NioSocketChannel
import io.netty.handler.codec.LengthFieldBasedFrameDecoder
import io.netty.handler.codec.LengthFieldPrepender
import io.netty.handler.codec.bytes.ByteArrayDecoder
import io.netty.handler.codec.bytes.ByteArrayEncoder
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import kotlin.math.max

class NettyManager(
    private val context: Context,
    private val onConnectionActive: () -> Unit,
    private val onConnectionInactive: () -> Unit,
    private val onTextMessageReceived: (String) -> Unit,
    private val onFileTransferProgress: (Int, String) -> Unit,
    private val onFileTransferFinished: (String) -> Unit
) {
    // --- Các hằng số cho giao thức ---
    companion object {
        const val TAG = "NettyManager"
        const val MAGIC_NUMBER = 0x1A2B3C4D
        const val HEADER_LENGTH = 25 // 4(magic) + 1(isPath) + 8(totalSize) + 8(offset) + 4(dataLength)
        const val CHUNK_SIZE = 150 * 1024 // Tăng chunk size lên 150KB để cải thiện hiệu năng
    }

    private val bossGroup = NioEventLoopGroup(1)
    private val workerGroup = NioEventLoopGroup()
    private val udpGroup = NioEventLoopGroup()
    private var channel: Channel? = null
    private var serverChannelFuture: ChannelFuture? = null

    // --- Biến phục vụ việc nhận file và tính tốc độ ---
    private var receivingFileOutputStream: FileOutputStream? = null
    private var receivingFileName: String? = null
    private var receivingFileTotalSize: Long = 0
    private var receivingStartTime: Long = 0

    private fun createChannelInitializer(): ChannelInitializer<SocketChannel> {
        return object : ChannelInitializer<SocketChannel>() {
            override fun initChannel(ch: SocketChannel) {
                this@NettyManager.channel = ch
                ch.pipeline()
                    .addLast("frameDecoder", LengthFieldBasedFrameDecoder(1048576, 0, 4, 0, 4))
                    .addLast("bytesDecoder", ByteArrayDecoder()) // Input là ByteArray
                    .addLast("frameEncoder", LengthFieldPrepender(4))
                    .addLast("bytesEncoder", ByteArrayEncoder())   // Output là ByteArray
                    .addLast("businessHandler", ManualPacketHandler()) // Handler tùy chỉnh của chúng ta
            }
        }
    }

    fun startUdpListener(port: Int, localIp: String) {
        val b = Bootstrap()
        b.group(udpGroup)
            .channel(NioDatagramChannel::class.java)
            .option(ChannelOption.SO_BROADCAST, true)
            .handler(object : SimpleChannelInboundHandler<DatagramPacket>() {
                override fun channelRead0(ctx: ChannelHandlerContext, packet: DatagramPacket) {
                    val request = packet.content().toString(Charset.defaultCharset())
                    if (request == "ANDROID_DISCOVERY_REQUEST") {
                        Log.d(TAG, "[UDP] Received discovery request from ${packet.sender()}")

                        val responseMsg = "PC_IP_RESPONSE:$localIp".toByteArray(Charset.defaultCharset())
                        val responsePacket = DatagramPacket(
                            Unpooled.copiedBuffer(responseMsg),
                            packet.sender()
                        )
                        ctx.writeAndFlush(responsePacket)
                    }
                }
            })

        try {
            b.bind(port).sync()
            Log.d(TAG, "[UDP] Listener started on port $port")
        } catch (e: Exception) {
            Log.e(TAG, "[UDP] Failed to start listener", e)
        }
    }

    fun discoverHostWithUdp(port: Int, broadcastAddress: InetAddress, onHostFound: (String) -> Unit, onHostNotFound: () -> Unit) {
        val b = Bootstrap()
        b.group(udpGroup)
            .channel(NioDatagramChannel::class.java)
            .option(ChannelOption.SO_BROADCAST, true)
            .handler(object : SimpleChannelInboundHandler<DatagramPacket>() {
                override fun channelRead0(ctx: ChannelHandlerContext, packet: DatagramPacket) {
                    val response = packet.content().toString(Charset.defaultCharset())
                    if (response.startsWith("PC_IP_RESPONSE:")) {
                        val hostIp = response.substringAfter("PC_IP_RESPONSE:")
                        Log.d(TAG, "[UDP] Host found at $hostIp")
                        onHostFound(hostIp)
                        ctx.close()
                    }
                }
            })

        try {
            val ch = b.bind(0).sync().channel()

            val requestMsg = "ANDROID_DISCOVERY_REQUEST".toByteArray(Charset.defaultCharset())
            val broadcastPacket = DatagramPacket(
                Unpooled.copiedBuffer(requestMsg),
                InetSocketAddress(broadcastAddress, port)
            )

            ch.writeAndFlush(broadcastPacket).sync()
            Log.d(TAG, "[UDP] Sent discovery broadcast to $broadcastAddress")

            ch.eventLoop().schedule({
                if (ch.isOpen) {
                    Log.d(TAG, "[UDP] Discovery timed out.")
                    onHostNotFound()
                    ch.close()
                }
            }, 5, TimeUnit.SECONDS)

        } catch (e: Exception) {
            Log.e(TAG, "[UDP] Failed to send discovery broadcast", e)
            onHostNotFound()
        }
    }

    fun sendTextMessage(text: String) {
        val textBytes = text.toByteArray(Charsets.UTF_8)
        val header = createHeader(isPath = false, totalSize = 0, offset = -1, dataLength = textBytes.size)
        val packet = header + textBytes
        channel?.takeIf { it.isActive }?.writeAndFlush(packet)
    }

    // *** HÀM GỬI FILE ĐÃ ĐƯỢC NÂNG CẤP ***
    fun sendFile(file: File) {
        val activeChannel = channel?.takeIf { it.isActive } ?: run {
            onFileTransferFinished("File send failed: Connection is not active.")
            return
        }


        Thread {
            try {
                // 1. Gửi gói tin path
                val pathBytes = file.name.toByteArray(Charsets.UTF_8)
                val pathPacket = createHeader(isPath = true, totalSize = file.length(), offset = 0, dataLength = pathBytes.size) + pathBytes
                activeChannel.writeAndFlush(pathPacket).sync()

                Log.d(TAG, "Sent file path packet for: ${file.name}")
                onFileTransferProgress(0, "Sending... ${file.name}")

                // 2. Đọc và gửi các chunk dữ liệu với cơ chế Back-Pressure và tính tốc độ
                val randomAccessFile = RandomAccessFile(file, "r")
                val buffer = ByteArray(CHUNK_SIZE)
                var bytesRead: Int
                var currentOffset: Long = 0
                val startTime = System.currentTimeMillis() // *** Bắt đầu tính giờ

                while (randomAccessFile.read(buffer).also { bytesRead = it } != -1) {

                    val dataToSend = if (bytesRead < CHUNK_SIZE) buffer.copyOf(bytesRead) else buffer
                    val dataPacket = createHeader(isPath = false, totalSize = file.length(), offset = currentOffset, dataLength = dataToSend.size) + dataToSend
                    activeChannel.writeAndFlush(dataPacket).sync()
                    currentOffset += bytesRead

                   /* if (currentOffset % (1024 * 1024) == 0L || currentOffset >= file.length()) {
                        activeChannel.flush() // Flush sau mỗi 1MB hoặc khi xong
                    }*/

                    // *** Tính toán và hiển thị tốc độ ***
                    val elapsedTimeInSeconds = max(1, (System.currentTimeMillis() - startTime)) / 1000.0
                    val speed = currentOffset / elapsedTimeInSeconds // Bytes per second
                    val speedString = formatSpeed(speed)
                    val progress = if (file.length() > 0) ((currentOffset * 100) / file.length()).toInt() else 0
                    onFileTransferProgress(progress, "Sending... $progress% ($speedString)")
                }

                randomAccessFile.close()
                activeChannel.flush()

                val totalTimeInSeconds = max(1, (System.currentTimeMillis() - startTime)) / 1000.0
                val averageSpeed = file.length() / totalTimeInSeconds
                val averageSpeedString = formatSpeed(averageSpeed)

                onFileTransferFinished("You: File sent successfully: ${file.name}. Average speed: $averageSpeedString")
                Log.d(TAG, "Finished sending file: ${file.name}. Average speed: $averageSpeedString")

            } catch (e: Exception) {
                Log.e(TAG, "File send error", e)
                onFileTransferFinished("File send error: ${e.message}")
            }
        }.start()
    }

    private fun createHeader(isPath: Boolean, totalSize: Long, offset: Long, dataLength: Int): ByteArray {
        val byteBuffer = ByteBuffer.allocate(HEADER_LENGTH)
        byteBuffer.putInt(MAGIC_NUMBER)
        byteBuffer.put(if (isPath) 1.toByte() else 0.toByte())
        byteBuffer.putLong(totalSize)
        byteBuffer.putLong(offset)
        byteBuffer.putInt(dataLength)
        return byteBuffer.array()
    }

    // *** HÀM MỚI: Định dạng tốc độ cho dễ đọc ***
    private fun formatSpeed(bytesPerSecond: Double): String {
        return when {
            bytesPerSecond > 1024 * 1024 -> String.format("%.2f MB/s", bytesPerSecond / (1024 * 1024))
            bytesPerSecond > 1024 -> String.format("%.2f KB/s", bytesPerSecond / 1024)
            else -> String.format("%.0f B/s", bytesPerSecond)
        }
    }

    inner class ManualPacketHandler : SimpleChannelInboundHandler<ByteArray>() {

        override fun channelActive(ctx: ChannelHandlerContext) {
            onConnectionActive()
        }

        override fun channelInactive(ctx: ChannelHandlerContext) {
            onConnectionInactive()
            receivingFileOutputStream?.close()
            receivingFileOutputStream = null
        }

        // *** HÀM ĐỌC DỮ LIỆU ĐÃ ĐƯỢC NÂNG CẤP ***
        override fun channelRead0(ctx: ChannelHandlerContext, msg: ByteArray) {
            if (msg.size < HEADER_LENGTH) {
                return
            }

            val byteBuffer = ByteBuffer.wrap(msg)
            val magic = byteBuffer.int
            if (magic != MAGIC_NUMBER) {
                return
            }

            val isPath = byteBuffer.get() == 1.toByte()
            val totalSize = byteBuffer.long
            val offset = byteBuffer.long
            val dataLength = byteBuffer.int
            val data = msg.copyOfRange(HEADER_LENGTH, HEADER_LENGTH + dataLength)

            if (offset == -1L) {
                onTextMessageReceived(data.toString(Charsets.UTF_8))
                return
            }

            if (isPath) {
                receivingFileName = data.toString(Charsets.UTF_8)
                receivingFileTotalSize = totalSize
                receivingStartTime = System.currentTimeMillis() // *** Bắt đầu tính giờ nhận
                Log.d(TAG, "Received path packet. Preparing to receive file: $receivingFileName ($receivingFileTotalSize bytes)")

                receivingFileOutputStream?.close()

                val downloadsDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                val targetFile = File(downloadsDir, "received_${receivingFileName!!}") // Thêm prefix để phân biệt
                receivingFileOutputStream = FileOutputStream(targetFile)
                onFileTransferProgress(0, "Receiving... $receivingFileName")
            } else {
                if (receivingFileOutputStream == null) {
                    return
                }

                receivingFileOutputStream?.channel?.position(offset)
                receivingFileOutputStream?.write(data)

                val newOffset = offset + data.size

                // *** Tính toán và hiển thị tốc độ nhận ***
                val elapsedTimeInSeconds = max(1, (System.currentTimeMillis() - receivingStartTime)) / 1000.0
                val speed = newOffset / elapsedTimeInSeconds // Bytes per second
                val speedString = formatSpeed(speed)
                val progress = if (receivingFileTotalSize > 0) ((newOffset * 100) / receivingFileTotalSize).toInt() else 0
                onFileTransferProgress(progress, "Receiving... $progress% ($speedString)")

                // --- PHẦN ĐƯỢC THAY ĐỔI ---
                if (newOffset >= receivingFileTotalSize) {
                    receivingFileOutputStream?.close()
                    receivingFileOutputStream = null

                    // Tính toán lại tốc độ trung bình toàn quá trình ở bên nhận
                    val totalTimeInSeconds = max(1, (System.currentTimeMillis() - receivingStartTime)) / 1000.0
                    val averageSpeed = receivingFileTotalSize / totalTimeInSeconds
                    val averageSpeedString = formatSpeed(averageSpeed)

                    onFileTransferFinished("Peer: File received successfully: $receivingFileName. Average speed: $averageSpeedString")
                    Log.d(TAG, "File reception complete: $receivingFileName. Average speed: $averageSpeedString")
                }
            }
        }

        override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
            Log.e(TAG, "Exception in pipeline", cause)
            receivingFileOutputStream?.close()
            ctx.close()
        }
    }

    fun startServer(port: Int) {
        try {
            val b = ServerBootstrap()
            b.group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel::class.java)
                .childOption(ChannelOption.SO_BACKLOG, 128)
                //.childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WriteBufferWaterMark(8 * 1024, 32 * 1024))
                .childHandler(createChannelInitializer())
            serverChannelFuture = b.bind(port).sync()
            Log.d(TAG, "Netty Server started on port $port")
            serverChannelFuture?.channel()?.closeFuture()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start Netty server", e)
            stop()
        }
    }

    fun startClient(host: String, port: Int) {
        try {
            val b = Bootstrap()
            b.group(workerGroup)
                .channel(NioSocketChannel::class.java)
                .option(ChannelOption.SO_KEEPALIVE, true)
                //.option(ChannelOption.WRITE_BUFFER_WATER_MARK, WriteBufferWaterMark(8 * 1024, 32 * 1024))
                .handler(createChannelInitializer())
            val future = b.connect(host, port).sync()
            Log.d(TAG, "Netty Client connected to $host:$port")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to connect Netty client", e)
            stop()
        }
    }

    fun stop() {
        serverChannelFuture?.channel()?.close()
        channel?.close()
        bossGroup.shutdownGracefully()
        workerGroup.shutdownGracefully()
        udpGroup.shutdownGracefully()
        Log.d(TAG, "Netty stopped.")
    }
}

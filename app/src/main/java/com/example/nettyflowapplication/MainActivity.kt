package com.example.nettyflowapplication

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import com.example.nettyflowapplication.ui.theme.NettyFlowApplicationTheme
import com.example.nettyflowapplication.wireless.NettyManager
import com.example.nettyflowapplication.wireless.SocketManager
import com.example.nettyflowapplication.wireless.WifiDirectManager
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.*
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import kotlin.math.min

class MainActivity : ComponentActivity() {

    // === UI STATE & COROUTINES ===
    private val messages = mutableStateListOf<String>()
    private val fileProgress = mutableStateOf(0)
    private val progressStatus = mutableStateOf("")
    private val isConnected = mutableStateOf(false)
    private val netScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var filePickerLauncher: ActivityResultLauncher<String>

    // === MANAGERS ===
    private lateinit var nettyManager: NettyManager
    private lateinit var socketManager: SocketManager
    private lateinit var wifiDirectManager: WifiDirectManager
    private var isUsingNetty = false

    // === WIFI-DIRECT STATE ===
    private val p2pInfo = mutableStateOf<WifiP2pInfo?>(null)
    private val thisDevice = mutableStateOf<WifiP2pDevice?>(null)
    private val showQrCode = mutableStateOf(false) // State để điều khiển hiển thị QR

    // === CONSTANTS ===
    private val TCP_PORT = 8086
    private val UDP_PORT = 8888

    private var isButtonClicked: Boolean = false

    // === ACTIVITY LAUNCHERS ===
    @RequiresApi(Build.VERSION_CODES.Q)
    private val qrCodeScannerLauncher = registerForActivityResult(ScanContract()) { result ->
        if (result.contents == null) {
            addMessage("[Scanner] Cancelled QR Code Scan")
        } else {
            val macAddress = result.contents
            //Thông's Tab S8 1e:f8:d0:07:5e:01
            // c6:ef:3d:23:07:d5
            onQrCodeScanned("c6:ef:3d:23:07:d5")
//            onQrCodeScanned(macAddress)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestAllPermissions()
        initializeManagers()
        initializeFilePicker()

        setContent {
            NettyFlowApplicationTheme {
                // Lấy thông tin từ State để quyết định UI
                val macAddress = thisDevice.value?.deviceAddress
                val shouldShowQr = showQrCode.value

                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    if (shouldShowQr) {
                        // HIỂN THỊ MÀN HÌNH QR CODE
                        QrCodeDisplay(
                            macAddress = macAddress,
                            onDismiss = { showQrCode.value = false }
                        )
                    } else {
                        // HIỂN THỊ MÀN HÌNH CHAT CHÍNH
                        ChatScreen(
                            messages = messages,
                            fileProgress = fileProgress.value,
                            progressStatus = progressStatus.value,
                            isConnected = isConnected.value,
                            // Callbacks for UI actions
                            onHost = { isUsingNetty = false; netScope.launch { socketManager.startHost() } },
                            onGuest = { isUsingNetty = false; netScope.launch { socketManager.startGuest() } },
                            onHost2 = { isUsingNetty = true; netScope.launch { startNettyHost() } },
                            onGuest2 = { isUsingNetty = true; netScope.launch { startNettyGuest() } },
                            onConnectToNettyHost = { ip -> isUsingNetty = true; netScope.launch { connectToNettyHost(ip) } },
                            onDiscoverAndConnectToPc = { isUsingNetty = true; netScope.launch { discoverAndConnectToPc() } },
                            onConnectToSocketPc = { ip -> isUsingNetty = false; netScope.launch { connectToSocketPc(ip) } },
                            onDiscoverAndConnectPcWithSocket = { isUsingNetty = false; netScope.launch { discoverAndConnectPcWithSocket() } },
                            onReceiverWifiDirectNetty = {
                                // Khi nhấn nút, bật cờ hiển thị QR và bắt đầu tạo nhóm
                                showQrCode.value = true
                                netScope.launch { startWifiDirectReceiver() }
                            },
                            onSenderWifiDirectNetty = { startWifiDirectSender() },
                            onPickFile = { filePickerLauncher.launch("*/*") },
                            onSendMessage = { msg ->
                                if (isUsingNetty) {
                                    nettyManager.sendTextMessage(msg)
                                    addMessage("[Netty You]: $msg")
                                } else {
                                    netScope.launch { socketManager.sendTextMessage(msg) }
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    private fun initializeManagers() {
        nettyManager = NettyManager(
            application,
            onConnectionActive = { runOnUiThread { isConnected.value = true; addMessage("[Netty] Connection Active.") } },
            onConnectionInactive = { runOnUiThread { isConnected.value = false; addMessage("[Netty] Connection Inactive.") } },
            onTextMessageReceived = { text -> addMessage("[Netty Peer]: $text") },
            onFileTransferProgress = { progress, status ->
                runOnUiThread {
                    fileProgress.value = progress
                    progressStatus.value = status
                }
            },
            onFileTransferFinished = { finalMessage ->
                addMessage(finalMessage)
                runOnUiThread {
                    fileProgress.value = 0
                    progressStatus.value = ""
                }
            }
        )

        socketManager = SocketManager(
            context = application,
            onMessage = { msg -> addMessage(msg) },
            onProgressUpdate = { progress, status ->
                runOnUiThread {
                    fileProgress.value = progress
                    progressStatus.value = status
                }
            },
            onConnectionChanged = { connected -> runOnUiThread { isConnected.value = connected } },
            onLogMessage = { log -> addMessage(log) }
        )

        wifiDirectManager = WifiDirectManager(
            context = this,
            onPeersChanged = { /* For future use: display list of peers */ },
            onConnectionInfoAvailable = { info ->
                p2pInfo.value = info
                val groupOwnerAddress = info.groupOwnerAddress
                if (info.groupFormed && isConnected.value.not() && groupOwnerAddress != null && isButtonClicked) {
                    if (info.isGroupOwner) {
                        addMessage("[WifiDirect] Group formed. I am the Group Owner (Server). info: $info")
                        netScope.launch {
                            delay(10000)
                            startNettyHostWithIp(groupOwnerAddress.hostAddress) }
                    } else {
                        addMessage("[WifiDirect] Connected to group. I am a Client. info: ${info.toString()}")
                        netScope.launch {
                           delay(9500)
                            val success = connectToNettyHost(groupOwnerAddress.hostAddress)
                           /* for (attempt in 1..maxRetries) {
                                addMessage("[Netty] Connection attempt $attempt/$maxRetries...")
                                val success = connectToNettyHost(groupOwnerAddress.hostAddress)
                                if (success) {
                                    addMessage("[Netty] Connection successful on attempt $attempt.")
                                    break // Thoát khỏi vòng lặp nếu kết nối thành công
                                } else {
                                    addMessage("[Netty] Connection attempt $attempt failed.")
                                    if (attempt < maxRetries) {
                                        delay(delayMillis) // Chờ trước khi thử lại
                                    } else {
                                        addMessage("[Netty] All connection attempts failed.")
                                    }
                                }
                            }*/
                        }
                    }
                } else if (!info.groupFormed && isConnected.value) {
                    addMessage("[WifiDirect] Connection lost or group dissolved.")
                    nettyManager.stop()
                    isConnected.value = false
                }
            },
            onThisDeviceChanged = { device ->
                // Đây là nơi MAC Address được lấy về và lưu vào State
                thisDevice.value = device
                Log.d("WifiDirectManager", "This device info updated. MAC: ${device.deviceAddress}")
            },
            onStatusChanged = { status ->
                addMessage("[WifiDirect] $status")
            }
        )
    }

    private fun initializeFilePicker() {
        filePickerLauncher = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            uri?.let {
                if (isUsingNetty) {
                    val file = getFileFromUri(it)
                    if (file != null) {
                        addMessage("[Netty You]: Sending file ${file.name}...")
                        nettyManager.sendFile(file)
                    } else {
                        addMessage("[Netty] Error: Could not get file from Uri.")
                    }
                } else {
                    netScope.launch { socketManager.sendFile(it) }
                }
            }
        }
    }

    private fun addMessage(message: String) {
        runOnUiThread {
            messages.add(0, message)
        }
    }

    // === ACTIVITY LIFECYCLE ===
    override fun onResume() {
        super.onResume()
        wifiDirectManager.registerReceiver()
    }

    override fun onPause() {
        super.onPause()
        wifiDirectManager.unregisterReceiver()
    }

    override fun onDestroy() {
        super.onDestroy()
        netScope.cancel()
        wifiDirectManager.removeGroup() // Quan trọng: Dọn dẹp group khi thoát app
        socketManager.closeConnection()
        nettyManager.stop()
    }

    // === WIFI-DIRECT ACTIONS ===
    private suspend fun startWifiDirectReceiver() = withContext(Dispatchers.IO) {
        if (!checkAndPromptLocationServices()) return@withContext
        isUsingNetty = true
        wifiDirectManager.removeGroup()
        delay(500)

        addMessage("[WifiDirect] Creating a group to act as Receiver...")
        wifiDirectManager.createGroup()
     /*   netScope.launch(Dispatchers.IO) {
            wifiDirectManager.discoverPeers()
        }*/
        isButtonClicked = true
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun startWifiDirectSender() {
        if (!checkAndPromptLocationServices()) return
        isUsingNetty = true
        addMessage("[WifiDirect] Starting discovery and preparing scanner...")
        netScope.launch(Dispatchers.IO) {
            wifiDirectManager.discoverPeers()
        }
        isButtonClicked = true
        // Mở màn hình Camera để quét QR
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("Scan the Receiver's QR Code")
            setCameraId(0)
            setBeepEnabled(true)
        }
        //Thông's Tab S8 1e:f8:d0:07:5e:01
        //onQrCodeScanned("1e:f8:d0:07:5e:01")
        qrCodeScannerLauncher.launch(options)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun onQrCodeScanned(macAddress: String) {
        addMessage("[WifiDirect] QR Scanned. MAC: $macAddress. Attempting to connect.")
        wifiDirectManager.setPeerAddress(macAddress)
        wifiDirectManager.connectToPeer(macAddress)
    }

    private suspend fun startNettyHostWithIp(ip: String?) = withContext(Dispatchers.IO) {
        if (ip == null) {
            addMessage("[Netty] Could not get Group Owner IP address.")
            return@withContext
        }
        addMessage("[Netty] Starting host at P2P IP: $ip:$TCP_PORT...")
        nettyManager.startServer(TCP_PORT)
    }

    // === LEGACY/PC CONNECTION ACTIONS ===
    private suspend fun connectToNettyHost(hostIp: String?): Boolean = withContext(Dispatchers.IO) {
        if (hostIp.isNullOrBlank()) {
            addMessage("[Netty] Host IP address is null or empty. Cannot connect.")
            return@withContext false
        }
        addMessage("[Netty] Connecting to host at $hostIp:$TCP_PORT...")
        try {
            nettyManager.startClient(hostIp, TCP_PORT)
            return@withContext false
        } catch (e: Exception) {
            val errorMessage = "[Netty] Error connecting to host: ${e.message}"
            addMessage(errorMessage)
        }
        return@withContext false
    }

    private suspend fun startNettyHost() = withContext(Dispatchers.IO) {
        val ip = getWifiIpAddress()
        if (ip == null) {
            addMessage("[Netty] Could not get local IP. Please connect to Wi-Fi.")
            return@withContext
        }
        addMessage("[Netty] Starting host at $ip:$TCP_PORT...")
        nettyManager.startUdpListener(UDP_PORT, ip)
        nettyManager.startServer(TCP_PORT)
    }

    private suspend fun startNettyGuest() = withContext(Dispatchers.IO) {
        addMessage("[Netty] Searching for Android host via UDP...")
        val broadcastAddress = InetAddress.getByName("255.255.255.255")
        nettyManager.discoverHostWithUdp(UDP_PORT, broadcastAddress,
            onHostFound = { hostIp ->
                addMessage("[Netty] Host found at $hostIp. Connecting...")
                netScope.launch { connectToNettyHost(hostIp) }
            },
            onHostNotFound = {
                addMessage("[Netty] No host found after 5 seconds.")
            }
        )
    }

    private suspend fun discoverAndConnectToPc() = withContext(Dispatchers.IO) {
        addMessage("[Netty] Searching for PC via UDP...")
        val broadcastAddress = InetAddress.getByName("255.255.255.255")
        nettyManager.discoverHostWithUdp(UDP_PORT, broadcastAddress,
            onHostFound = { hostIp ->
                addMessage("[Netty] PC found at $hostIp. Connecting...")
                netScope.launch { connectToNettyHost(hostIp) }
            },
            onHostNotFound = {
                addMessage("[Netty] No PC server found after 5 seconds.")
            }
        )
    }

    private suspend fun discoverAndConnectPcWithSocket() = withContext(Dispatchers.IO) {
        addMessage("[Socket] Searching for PC/Host via UDP...")
        try {
            socketManager.startGuest()
        } catch (e: Exception) {
            addMessage("[Socket] Error finding or connecting to PC/Host: ${e.message}")
        }
    }

    private suspend fun connectToSocketPc(hostIp: String) = withContext(Dispatchers.IO) {
        if (hostIp.isBlank()) {
            addMessage("[Socket] IP Address cannot be empty for manual connection.")
            return@withContext
        }
        addMessage("[Socket] Manually connecting to PC at $hostIp:$TCP_PORT...")
        try {
            socketManager.connectToIp(hostIp, TCP_PORT)
        } catch (e: Exception) {
            addMessage("[Socket] Error connecting to PC: ${e.message}")
        }
    }


    // === HELPERS ===
    private fun getFileFromUri(uri: Uri): File? {
        return try {
            val fileName = contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                cursor.moveToFirst()
                cursor.getString(nameIndex)
            } ?: "temp_file"

            val tempFile = File(cacheDir, fileName)
            contentResolver.openInputStream(uri)?.use { inputStream ->
                FileOutputStream(tempFile).use { outputStream ->
                    inputStream.copyTo(outputStream)
                }
            }
            tempFile
        } catch (e: Exception) {
            Log.e("MainActivity", "Error getting file from Uri", e)
            null
        }
    }

    private fun getWifiIpAddress(): String? {
        val wifiManager = applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager
        val ipAddress = wifiManager.connectionInfo.ipAddress
        if (ipAddress == 0) return null
        return String.format(
            "%d.%d.%d.%d",
            ipAddress and 0xff,
            ipAddress shr 8 and 0xff,
            ipAddress shr 16 and 0xff,
            ipAddress shr 24 and 0xff
        )
    }

    private fun requestAllPermissions() {
        val permissionsToRequest = mutableListOf<String>()

        // Quyền cho Wifi-Direct
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissionsToRequest.add(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            permissionsToRequest.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        // Quyền cho Camera
        permissionsToRequest.add(Manifest.permission.CAMERA)

        // Quyền truy cập file
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                startActivity(intent)
            }
        } else if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            permissionsToRequest.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            permissionsToRequest.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        val permissionsNotGranted = permissionsToRequest.filter {
            ActivityCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()

        if (permissionsNotGranted.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, permissionsNotGranted, 0)
        }
    }

    private fun checkAndPromptLocationServices(): Boolean {
        val locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        var isGpsEnabled = false
        try {
            isGpsEnabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
        } catch (e: Exception) {
            e.printStackTrace()
        }

        if (!isGpsEnabled) {
            // Hiển thị dialog hướng dẫn người dùng
            AlertDialog.Builder(this)
                .setTitle("Location Services Required")
                .setMessage("Wifi-Direct needs Location Services to be enabled to discover nearby devices. Please enable it in your device settings.")
                .setPositiveButton("Open Settings") { _, _ ->
                    startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                }
                .setNegativeButton("Cancel", null)
                .show()
            return false
        }
        return true
    }
}

// === UI COMPOSABLES ===

@Composable
fun QrCodeDisplay(macAddress: String?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val qrCodeBitmap = remember(macAddress) {
        if (macAddress == null) return@remember null
        try {
            val displayMetrics = context.resources.displayMetrics
            val smallerDimension = min(displayMetrics.widthPixels, displayMetrics.heightPixels) * 0.75
            val barcodeEncoder = BarcodeEncoder()
            barcodeEncoder.encodeBitmap(macAddress, BarcodeFormat.QR_CODE, smallerDimension.toInt(), smallerDimension.toInt())
        } catch (e: Exception) {
            Log.e("QrCodeDisplay", "Error generating QR Code Bitmap", e)
            null
        }
    }

    // Giao diện lớp phủ
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.8f))
            .clickable(onClick = onDismiss),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(16.dp))
                .padding(32.dp)
        ) {
            Text("Scan this QR Code", style = MaterialTheme.typography.headlineSmall)
            if (macAddress == null) {
                // Trường hợp 1: Đang chờ thông tin thiết bị
                CircularProgressIndicator()
                Text("Waiting for device info...\nPlease ensure Wifi-Direct is enabled.", textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp))
            } else if (qrCodeBitmap != null) {
                // Trường hợp 2: Đã có MAC và tạo QR thành công
                Image(bitmap = qrCodeBitmap.asImageBitmap(), contentDescription = "QR Code with MAC Address", modifier = Modifier.size(256.dp))
                Text("Your device address:", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
                Text(macAddress, style = MaterialTheme.typography.bodyLarge)
            } else {
                // Trường hợp 3: Có MAC nhưng thư viện tạo QR bị lỗi
                Text("Error generating QR Code.", color = MaterialTheme.colorScheme.error)
                Text("Device MAC: $macAddress")
            }
            Button(onClick = onDismiss, modifier = Modifier.padding(top = 16.dp)) {
                Text("Close")
            }
        }
    }
}


@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ChatScreen(
    messages: List<String>, fileProgress: Int, progressStatus: String, isConnected: Boolean,
    // Legacy/PC Callbacks
    onHost: () -> Unit, onGuest: () -> Unit,
    onHost2: () -> Unit, onGuest2: () -> Unit,
    onConnectToNettyHost: (String) -> Unit, onDiscoverAndConnectToPc: () -> Unit,
    onConnectToSocketPc: (String) -> Unit, onDiscoverAndConnectPcWithSocket: () -> Unit,
    // Wifi-Direct Callbacks
    onReceiverWifiDirectNetty: () -> Unit,
    onSenderWifiDirectNetty: () -> Unit,
    // Actions
    onPickFile: () -> Unit,
    onSendMessage: (String) -> Unit
) {
    var input by remember { mutableStateOf("") }
    val tabs = listOf("Server", "Client", "PC")
    val pagerState = rememberPagerState { tabs.size }
    val coroutineScope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .background(MaterialTheme.colorScheme.primary)
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "📂 File Chat",
                    color = MaterialTheme.colorScheme.onPrimary,
                    style = MaterialTheme.typography.titleLarge
                )
            }
        },
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 8.dp, vertical = 6.dp)
            ) {
                if (fileProgress > 0 && fileProgress <= 100) {
                    LinearProgressIndicator(progress = fileProgress / 100f, modifier = Modifier.fillMaxWidth())
                    Text(text = progressStatus, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 4.dp, top = 2.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onPickFile, enabled = isConnected) { Icon(Icons.Default.AttachFile, contentDescription = "Attach") }
                    OutlinedTextField(
                        value = input, onValueChange = { input = it }, placeholder = { Text("Type message...") },
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 4.dp), singleLine = true, enabled = isConnected
                    )
                    IconButton(onClick = {
                        val msg = input.trim()
                        if (msg.isNotEmpty()) {
                            onSendMessage(msg)
                            input = ""
                        }
                    }, enabled = isConnected) { Icon(Icons.Default.Send, contentDescription = "Send") }
                }
            }
        }
    ) { innerPadding ->
        Column(modifier = Modifier.padding(innerPadding).fillMaxSize()) {
            if (!isConnected) {
                Column {
                    TabRow(selectedTabIndex = pagerState.currentPage) {
                        tabs.forEachIndexed { index, title ->
                            Tab(
                                selected = pagerState.currentPage == index,
                                onClick = { coroutineScope.launch { pagerState.animateScrollToPage(index) } },
                                text = { Text(title) }
                            )
                        }
                    }
                    HorizontalPager(state = pagerState, modifier = Modifier.fillMaxWidth()) { page ->
                        when (page) {
                            0 -> Column(modifier = Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Đóng vai trò là máy nhận (Server)", style = MaterialTheme.typography.titleMedium)
                                Button(onClick = onHost, modifier = Modifier.fillMaxWidth()) { Text("Server (Socket)") }
                                Button(onClick = onHost2, modifier = Modifier.fillMaxWidth()) { Text("Server (Netty - AP Mode)") }
                                Divider(modifier = Modifier.padding(vertical = 8.dp))
                                Text("Nhận qua Wifi-Direct (khuyến khích)", style = MaterialTheme.typography.titleMedium)
                                Button(onClick = onReceiverWifiDirectNetty, modifier = Modifier.fillMaxWidth()) { Text("Receiver (Wifi-Direct Netty)") }
                            }
                            1 -> Column(modifier = Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Đóng vai trò là máy gửi (Client)", style = MaterialTheme.typography.titleMedium)
                                Button(onClick = onGuest, modifier = Modifier.fillMaxWidth()) { Text("Client (Socket)") }
                                Button(onClick = onGuest2, modifier = Modifier.fillMaxWidth()) { Text("Client (Netty - AP Mode)") }
                                Divider(modifier = Modifier.padding(vertical = 8.dp))
                                Text("Gửi qua Wifi-Direct (khuyến khích)", style = MaterialTheme.typography.titleMedium)
                                Button(onClick = onSenderWifiDirectNetty, modifier = Modifier.fillMaxWidth()) { Text("Sender (Wifi-Direct Netty)") }
                            }
                            2 -> {
                                var pcIpAddress by remember { mutableStateOf("") }
                                Column(modifier = Modifier.padding(16.dp).fillMaxHeight().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text("Kết nối PC (Netty)", style = MaterialTheme.typography.titleMedium)
                                    Button(onClick = { onDiscoverAndConnectToPc() }, modifier = Modifier.fillMaxWidth()) {
                                        Text("1. Tự động tìm và kết nối (Netty)")
                                    }
                                    Button(onClick = { onConnectToNettyHost(pcIpAddress) }, modifier = Modifier.fillMaxWidth(), enabled = pcIpAddress.isNotBlank()) {
                                        Text("2. Kết nối thủ công (Netty)")
                                    }
                                    Divider(modifier = Modifier.padding(vertical = 16.dp))

                                    Text("Kết nối PC (Socket)", style = MaterialTheme.typography.titleMedium)
                                    Button(onClick = { onDiscoverAndConnectPcWithSocket() }, modifier = Modifier.fillMaxWidth()) {
                                        Text("1. Tự động tìm và kết nối (Socket)")
                                    }
                                    Button(onClick = { onConnectToSocketPc(pcIpAddress) }, modifier = Modifier.fillMaxWidth(), enabled = pcIpAddress.isNotBlank()) {
                                        Text("2. Kết nối thủ công (Socket)")
                                    }
                                    Divider(modifier = Modifier.padding(vertical = 16.dp))

                                    OutlinedTextField(
                                        value = pcIpAddress,
                                        onValueChange = { pcIpAddress = it },
                                        label = { Text("Nhập IP PC cho kết nối thủ công") },
                                        modifier = Modifier.fillMaxWidth(),
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone)
                                    )
                                }
                            }
                        }
                    }
                }
                Divider()
            }
            LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth().padding(8.dp), reverseLayout = true) {
                items(messages) { msg ->
                    Text(text = msg, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
                }
            }
        }
    }
}

package com.example.nettyflowapplication.wireless

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresPermission
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File

@SuppressLint("MissingPermission")
class WifiDirectManager(
    private val context: Context,
    private val onPeersChanged: (List<WifiP2pDevice>) -> Unit,
    private val onConnectionInfoAvailable: (WifiP2pInfo) -> Unit,
    private val onThisDeviceChanged: (WifiP2pDevice) -> Unit,
    private val onStatusChanged: (String) -> Unit
) {
    private val wifiP2pManager: WifiP2pManager? by lazy {
        context.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager?
    }
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null
    private val intentFilter = IntentFilter()

    companion object {
        private const val TAG = "WifiDirectManager"
        private const val INVALID_MAC = "02:00:00:00:00:00"
    }
    var myAddress: String? = "initial"
    private var retryCount = 0
    private var isRetrying = false

    init {
        requestGroupInfo() {

        }
        channel = wifiP2pManager?.initialize(context, Looper.getMainLooper(), null)
        intentFilter.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
        intentFilter.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
        intentFilter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        intentFilter.addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
    }

    /**
     * Request device info explicitly. Should be called after WiFi Direct is enabled
     * and permissions are granted.
     * @param resetRetryCount If true, reset the retry counter (for new requests)
     */
    @RequiresPermission
    fun requestDeviceInfo(resetRetryCount: Boolean = true) {
        if (!checkPermission()) {
            Log.w(TAG, "Permission not granted, cannot request device info")
            return
        }


        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            wifiP2pManager?.requestDeviceInfo(channel!!) { device ->
                Log.d(TAG, "Device MAC address retrieved: ${device?.deviceAddress}")
                Log.d(TAG, "Device name retrieved: ${device?.deviceName}")
                // Notify callback if device info is valid
                device?.let { onThisDeviceChanged(it) }
            }
        }
    }


// THÊM HÀM MỚI NÀY VÀO
    /**
     * Yêu cầu thông tin về nhóm Wi-Fi P2P hiện tại một cách bất đồng bộ.
     * @param onGroupInfoReceived Callback sẽ được gọi với đối tượng WifiP2pGroup khi có kết quả.
     *                            Đối tượng này có thể là null nếu thiết bị không ở trong một nhóm.
     */
    fun requestGroupInfo(onGroupInfoReceived: (WifiP2pGroup?) -> Unit) {
        if (!checkPermission()) {
            Log.w(TAG, "Permission denied, cannot request group info.")
            onGroupInfoReceived(null)
            return
        }

        channel?.also { chan ->
            wifiP2pManager?.requestGroupInfo(chan) { group ->
                if (group != null) {
                    Log.d(TAG, "Group Info available. Owner: ${group.owner.deviceName}, MAC: ${group.owner.deviceAddress}")
                } else {
                    Log.d(TAG, "Not currently in a P2P group or failed to get info.")
                }
                // Trả kết quả (group hoặc null) về cho nơi gọi hàm
                onGroupInfoReceived(group)
            }
        } ?: onGroupInfoReceived(null) // Gọi callback với null nếu channel không tồn tại
    }

    var attemp = 0
    // *** THAY ĐỔI 1: THÊM LOG CHI TIẾT VÀO LISTENER ***
    private val peerListListener = WifiP2pManager.PeerListListener { peers ->
        val peerList = peers.deviceList.toList()
        onPeersChanged(peerList) // Gửi danh sách đã được làm mới về cho MainActivity

        if (peerList.isEmpty()) {
            Log.d(TAG, "PeerListListener: No peers found.")
            onStatusChanged("No devices found nearby.")
        } else {
            val builder = StringBuilder("PeerListListener: Peers Found (${peerList.size}):\n")
            peerList.forEachIndexed { index, device ->
                builder.append("  ${index + 1}: ${device.deviceName} - ${device.deviceAddress}\n")
            }
            Log.d(TAG, builder.toString() + " peerAddress: $peerAddress")
            // Gửi thông báo về UI để người dùng biết đã tìm thấy thiết bị
            onStatusChanged("${peerList.size} device(s) found.")
            peerList.forEach {
                if (it.deviceAddress == peerAddress &&  attemp < 100) {
                    onStatusChanged("$peerAddress peerAddress.")
                    attemp ++
                  // connectToPeer(it.deviceAddress)
                } }
        }
    }

    private val connectionInfoListener = WifiP2pManager.ConnectionInfoListener { info ->
        onConnectionInfoAvailable(info)
        Log.d(TAG, "Connection info available. Group formed: ${info.groupFormed}, Is group owner: ${info.isGroupOwner}")
    }

    fun registerReceiver() {
        if (receiver == null) {
            receiver = WifiDirectBroadcastReceiver()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, intentFilter, Context.RECEIVER_EXPORTED)
            } else {
                context.registerReceiver(receiver, intentFilter)
            }
        }
    }

    fun unregisterReceiver() {
        receiver?.let {
            context.unregisterReceiver(it)
            receiver = null
        }
    }

    fun discoverPeers() {
        if (!checkPermission()) {
            onStatusChanged("Permission required for discovering peers.")
            return
        }
        // Dừng lần tìm kiếm cũ trước khi bắt đầu lần mới để tránh lỗi "BUSY"
        wifiP2pManager?.stopPeerDiscovery(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.d(TAG, "stopPeerDiscovery success")
                // Bắt đầu tìm kiếm mới
                wifiP2pManager!!.discoverPeers(channel, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        onStatusChanged("Peer discovery initiated...")
                        Log.d(TAG, "discoverPeers onSuccess")
                    }

                    override fun onFailure(reasonCode: Int) {
                        onStatusChanged("Peer discovery failed: ${getReason(reasonCode)}")
                        Log.e(TAG, "discoverPeers onFailure: ${getReason(reasonCode)}")
                    }
                })
            }

            override fun onFailure(reasonCode: Int) {
                Log.e(TAG, "stopPeerDiscovery failed: ${getReason(reasonCode)}")
                // Vẫn thử bắt đầu tìm kiếm mới
                wifiP2pManager!!.discoverPeers(channel, null)
            }
        })
    }

    fun connectToPeer(deviceAddress: String) {
        if (!checkPermission()) {
            Log.d(TAG, "checkPermission no permission")
            onStatusChanged("Permission required for connecting.")
            return
        }
        val config = WifiP2pConfig().apply {
            this.deviceAddress = deviceAddress
            this.wps.setup = WpsInfo.PBC
            //this.groupOwnerIntent = 0
        }
        wifiP2pManager?.connect(channel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                onStatusChanged("Connection request sent to $deviceAddress...")
                Log.d(TAG, "connect onSuccess")
            }
            override fun onFailure(reasonCode: Int) {
                onStatusChanged("Connection failed: ${getReason(reasonCode)}")
                Log.e(TAG, "connect onFailure: ${getReason(reasonCode)}")
            }
        })
    }

    fun createGroup() {
        if (!checkPermission()) {
            onStatusChanged("Permission required for creating a group.")
            return
        }
        wifiP2pManager?.createGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                onStatusChanged("Group created. Waiting for clients...")
                Log.d(TAG, "createGroup onSuccess")

                // Sau khi tạo nhóm thành công, bạn có thể gọi các hàm này để lấy thông tin:

                // 1. Lấy thông tin nhóm (sẽ cho thấy bạn là chủ nhóm)
                requestGroupInfo { group ->
                    if (group != null) {
                        Log.i(TAG, "[GroupInfo] I am the owner: ${group.owner.deviceName}, MAC: ${group.owner.deviceAddress}")
                    }
                }

                // 2. Lấy thông tin của chính thiết bị này (cũng sẽ cho ra MAC của bạn)
                // Lưu ý: Việc này thường không cần thiết vì BroadcastReceiver sẽ làm việc này.
                // Nhưng chúng ta có thể gọi để kiểm tra.
                requestDeviceInfo()
            }

            override fun onFailure(reasonCode: Int) {
                onStatusChanged("Group creation failed: ${getReason(reasonCode)}")
                Log.e(TAG, "createGroup onFailure: ${getReason(reasonCode)}")
            }
        })
    }

    // *** THAY ĐỔI 2: SỬA LẠI HÀM NÀY CHO AN TOÀN HƠN ***
    fun removeGroup() {
        // Sử dụng toán tử ?. an toàn thay vì !! để tránh NullPointerException
        wifiP2pManager?.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                onStatusChanged("Group removed successfully.")
                Log.d(TAG, "removeGroup onSuccess")
            }

            override fun onFailure(reason: Int) {
                // Ngay cả khi thất bại, có thể group đã không tồn tại, nên không cần báo lỗi quá chi tiết
                onStatusChanged("Attempted to remove group: ${getReason(reason)}")
                Log.w(TAG, "removeGroup onFailure: ${getReason(reason)}")
            }
        })
    }

    private fun checkPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        return ActivityCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun getReason(reasonCode: Int): String {
        return when (reasonCode) {
            WifiP2pManager.P2P_UNSUPPORTED -> "P2P is not supported on this device."
            WifiP2pManager.ERROR -> "Internal error."
            WifiP2pManager.BUSY -> "Framework is busy and cannot service the request."
            else -> "Unknown error."
        }
    }

    private var peerAddress = ""
    fun setPeerAddress(macAddress: String) {
        peerAddress = macAddress
    }

    fun getGoMac(): String? {
        val arp = File("/proc/net/arp")
        if (!arp.exists()) return null

        arp.forEachLine { line ->
            val parts = line.split("\\s+".toRegex())
            if (parts.size >= 6 && parts[0] == "192.168.49.1") {
                //return parts[3]   // MAC
            }
        }
        return null
    }


    inner class WifiDirectBroadcastReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = intent.action
             Log.d(TAG, "Received action: $action") // Có thể bỏ log này nếu quá nhiều

            when (action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    val isEnabled = state == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    onStatusChanged(if (isEnabled) "Wifi-Direct is ON" else "Wifi-Direct is OFF")
                    requestDeviceInfo(true)
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    if (checkPermission()) {
                        wifiP2pManager?.requestPeers(channel, peerListListener)
                    }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    wifiP2pManager?.requestConnectionInfo(channel, connectionInfoListener)
                }
                WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                    val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE, WifiP2pDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE)
                    }
                    device?.let {
                        onThisDeviceChanged(it)
                    }
                }
            }
        }
    }
}

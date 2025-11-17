package com.example.nettyflowapplication

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.Button
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@OptIn(ExperimentalFoundationApi::class) // Thêm import này cho Pager
@Composable
fun ChatScreen(
    messages: List<String>,
    fileProgress: Int,
    progressStatus: String,
    isConnected: Boolean,
    onHost: () -> Unit,
    onGuest: () -> Unit,
    onConnectToNettyPc: (String) -> Unit,
    onDiscoverAndConnectToPc: () -> Unit,
    onConnectToSocketPc: (String) -> Unit,
    onDiscoverAndConnectPcWithSocket: () -> Unit,
    onReceiverAPNetty: () -> Unit,
    onSenderApNetty: () -> Unit,
    onReceiverWifiDirectNetty: () -> Unit,
    onSenderWifiDirectNetty: () -> Unit,
    onPickFile: () -> Unit,
    onSendMessage: (String) -> Unit
) {
    var input by remember { mutableStateOf("") }
    val tabs = listOf("Receiver", "Sender", "PC")
    val pagerState = rememberPagerState { tabs.size }
    val coroutineScope = rememberCoroutineScope()

    Scaffold(
        topBar = {
            // Tự tạo một TopBar đơn giản bằng Row để thay thế
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp) // Chiều cao tiêu chuẩn của TopAppBar
                    .background(MaterialTheme.colorScheme.primary) // Lấy màu nền từ Theme
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "📂 File Chat",
                    color = MaterialTheme.colorScheme.onPrimary, // Lấy màu chữ từ Theme
                    style = MaterialTheme.typography.titleLarge // Kiểu chữ tiêu đề
                )
            }
        },
        bottomBar = {
            if (isConnected) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 10.dp)
                ) {
                    if (fileProgress in 1..100) {
                        LinearProgressIndicator(progress = fileProgress / 100f, modifier = Modifier.fillMaxWidth())
                        Text(text = progressStatus, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 4.dp, top = 2.dp))
                    }
                    if (fileProgress in 1..100) {
                        Spacer(modifier = Modifier.height(8.dp))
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
        }
    ) { innerPadding ->
        Column(modifier = Modifier
            .padding(innerPadding)
            .fillMaxSize()) {

            if (!isConnected) { // Chỉ hiển thị các nút này khi chưa kết nối
                Column {
                    TabRow(selectedTabIndex = pagerState.currentPage) {
                        tabs.forEachIndexed { index, title ->
                            Tab(
                                selected = pagerState.currentPage == index,
                                onClick = {
                                    coroutineScope.launch { pagerState.animateScrollToPage(index) }
                                },
                                text = { Text(title) }
                            )
                        }
                    }
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxWidth()
                    ) { page ->
                        when (page) {
                            // Tab 0: Tạo Kết Nối (Host)
                            0 -> Column(
                                modifier = Modifier.padding(16.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text("Chọn phương thức để thiết bị khác kết nối vào bạn:", style = MaterialTheme.typography.bodyLarge)
                                Button(onClick = onHost, modifier = Modifier.fillMaxWidth()) { Text("Receiver (AP-Socket)") }
                                Button(onClick = onReceiverAPNetty, modifier = Modifier.fillMaxWidth()) { Text("Receiver (AP-Netty)") }
                                Button(onClick = onReceiverAPNetty, modifier = Modifier.fillMaxWidth()) { Text("Receiver (Wifi-Direct-Netty)") }
                            }
                            // Tab 1: Tham Gia (Guest)
                            1 -> Column(
                                modifier = Modifier.padding(16.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text("Chọn thiết bị bạn muốn kết nối đến:", style = MaterialTheme.typography.bodyLarge)
                                Button(onClick = onGuest, modifier = Modifier.fillMaxWidth()) { Text("Sender (AP-Socket)") }
                                Button(onClick = onSenderApNetty, modifier = Modifier.fillMaxWidth()) { Text("Sender (AP-Socket)") }
                                Button(onClick = onReceiverAPNetty, modifier = Modifier.fillMaxWidth()) { Text("Sender (Wifi-Direct-Netty)") }
                                Divider(modifier = Modifier.padding(vertical = 8.dp))
                               //Button(onClick = onConnectToPc, modifier = Modifier.fillMaxWidth()) { Text("Kết nối đến PC") }
                            }
                            2 -> {
                                var pcIpAddress by remember { mutableStateOf("") }
                                Column(
                                    modifier = Modifier
                                        .padding(16.dp)
                                        .fillMaxHeight() // Cho phép cuộn nếu nội dung dài
                                        .verticalScroll(rememberScrollState()), // Thêm thanh cuộn
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    // --- PHẦN KẾT NỐI BẰNG NETTY ---
                                    Text("Kết nối PC (Netty)", style = MaterialTheme.typography.titleMedium)
                                    // Nút tìm tự động
                                    Button(
                                        onClick = { onDiscoverAndConnectToPc() }, // Gọi hàm Netty
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("1. Tự động tìm và kết nối (Netty)")
                                    }
                                    // Nút kết nối thủ công
                                    Button(
                                        onClick = { onConnectToNettyPc(pcIpAddress) },
                                        modifier = Modifier.fillMaxWidth(),
                                        enabled = pcIpAddress.isNotBlank()
                                    ) {
                                        Text("2. Kết nối thủ công (Netty)")
                                    }

                                    Divider(modifier = Modifier.padding(vertical = 16.dp))

                                    // --- PHẦN KẾT NỐI BẰNG SOCKET ---
                                    Text("Kết nối PC (Socket)", style = MaterialTheme.typography.titleMedium)
                                    // Nút tìm tự động
                                    Button(
                                        onClick = { onDiscoverAndConnectPcWithSocket() }, // <-- Gọi hàm Socket mới
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("1. Tự động tìm và kết nối (Socket)")
                                    }
                                    // Nút kết nối thủ công
                                    Button(
                                        onClick = { onConnectToSocketPc(pcIpAddress) }, // <-- Gọi hàm Socket mới
                                        modifier = Modifier.fillMaxWidth(),
                                        enabled = pcIpAddress.isNotBlank()
                                    ) {
                                        Text("2. Kết nối thủ công (Socket)")
                                    }

                                    Divider(modifier = Modifier.padding(vertical = 16.dp))

                                    // Ô nhập IP chung cho cả hai
                                    OutlinedTextField(
                                        value = pcIpAddress,
                                        onValueChange = { pcIpAddress = it },
                                        label = { Text("Nhập địa chỉ IP của PC cho kết nối thủ công") },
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
            // ===============================================

            LazyColumn(modifier = Modifier
                .weight(1f) // Chiếm phần còn lại
                .fillMaxWidth()
                .padding(8.dp), reverseLayout = true) {
                items(messages) { msg ->
                    Text(
                        text = msg,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                    )
                }
            }
        }
    }
}

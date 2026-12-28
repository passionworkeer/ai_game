package com.aiyougame.companion.ui.chat

import android.Manifest
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.aiyougame.companion.speech.VoiceRecognitionManager
import com.aiyougame.companion.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel = hiltViewModel(),
    onNavigateToProfile: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToPurchase: () -> Unit,
    onNavigateToCharacterSelect: () -> Unit,
    onBack: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsState()
    val sessionId = uiState.sessionId
    var inputText by remember(sessionId) { mutableStateOf("") }
    var voiceState by remember(sessionId) { mutableStateOf<VoiceRecognitionManager.State>(VoiceRecognitionManager.State.Idle) }
    var showVoicePermissionDenied by remember(sessionId) { mutableStateOf(false) }
    var showImageError by remember(sessionId) { mutableStateOf<String?>(null) }
    var pendingPermission by remember(sessionId) { mutableStateOf(false) }
    var pendingCaption by remember(sessionId) { mutableStateOf<String?>(null) }

    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is ChatViewModel.UiEvent.Error -> snackbar.showSnackbar(event.message)
            }
        }
    }
    val voiceManager = viewModel.voiceRecognitionManager
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, voiceManager) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) voiceManager.cancel()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            voiceManager.cancel()
        }
    }

    LaunchedEffect(viewModel, sessionId) {
        viewModel.voiceState.collect { state ->
            voiceState = state
            if (state is VoiceRecognitionManager.State.Done) {
                inputText = state.text.take(ChatViewModel.MAX_MESSAGE_LENGTH)
                viewModel.voiceRecognitionManager.reset()
            }
        }
    }

    // Permission launcher
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!pendingPermission || viewModel.uiState.value.sessionId != sessionId) return@rememberLauncherForActivityResult
        pendingPermission = false
        if (granted) {
            voiceManager.startRecording()
        } else {
            showVoicePermissionDenied = true
        }
    }

    // Image picker launcher
    val imagePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        val caption = pendingCaption
        pendingCaption = null
        if (uri == null || caption == null || viewModel.uiState.value.sessionId != sessionId) {
            return@rememberLauncherForActivityResult
        }
        coroutineScope.launch {
            try {
                val (rgb, w, h) = decodeToRgb(context, uri)
                viewModel.sendImageMessage(rgb, w, h, caption, sessionId)
                if (inputText == caption) inputText = ""
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                showImageError = "图片读取失败，请重新选择"
            }
        }
    }

    ChatScreenContent(
        uiState = uiState,
        snackbar = snackbar,
        inputText = inputText,
        voiceState = voiceState,
        onInputChanged = { if (it.length <= ChatViewModel.MAX_MESSAGE_LENGTH) inputText = it },
        onSend = {
            if (inputText.isNotBlank()) {
                viewModel.sendMessage(inputText)
                inputText = ""
            }
        },
        onPickImage = {
            pendingCaption = inputText
            imagePickerLauncher.launch("image/*")
        },
        onVoiceClick = {
            when (voiceState) {
                VoiceRecognitionManager.State.Idle -> {
                    if (voiceManager.hasPermission()) {
                        voiceManager.startRecording()
                    } else {
                        pendingPermission = true
                        permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
                is VoiceRecognitionManager.State.Recording -> voiceManager.stopRecording()
                is VoiceRecognitionManager.State.Error -> voiceManager.reset()
                is VoiceRecognitionManager.State.Recognizing, is VoiceRecognitionManager.State.Done -> Unit
            }
        },
        onVoiceCancel = voiceManager::cancel,
        onNavigateToProfile = onNavigateToProfile,
        onNavigateToSettings = onNavigateToSettings,
        onNavigateToPurchase = onNavigateToPurchase,
        onNavigateToCharacterSelect = onNavigateToCharacterSelect,
        onBack = onBack,
    )

    if (showVoicePermissionDenied) {
        AlertDialog(
            onDismissRequest = { showVoicePermissionDenied = false },
            title = { Text("麦克风权限") },
            text = { Text("语音输入需要麦克风权限，请在设置中开启。") },
            confirmButton = {
                TextButton(onClick = { showVoicePermissionDenied = false }) {
                    Text("确定")
                }
            }
        )
    }

    showImageError?.let { msg ->
        AlertDialog(
            onDismissRequest = { showImageError = null },
            title = { Text("图片发送失败") },
            text = { Text(msg) },
            confirmButton = {
                TextButton(onClick = { showImageError = null }) { Text("确定") }
            }
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatScreenContent(
    uiState: ChatViewModel.UiState,
    snackbar: SnackbarHostState,
    inputText: String,
    voiceState: VoiceRecognitionManager.State,
    onInputChanged: (String) -> Unit,
    onSend: () -> Unit,
    onPickImage: () -> Unit,
    onVoiceClick: () -> Unit,
    onVoiceCancel: () -> Unit,
    onNavigateToProfile: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToPurchase: () -> Unit,
    onNavigateToCharacterSelect: () -> Unit,
    onBack: () -> Unit,
) {
    val listState = rememberLazyListState()
    LaunchedEffect(uiState.messages.size) {
        if (uiState.messages.isNotEmpty()) {
            listState.animateScrollToItem(uiState.messages.size - 1)
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回"
                        )
                    }
                },
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(end = 8.dp)
                    ) {
                        Surface(
                            onClick = onNavigateToProfile,
                            shape = CircleShape,
                            modifier = Modifier.size(36.dp).semantics { contentDescription = "个人资料" },
                            color = Color(0xFFE1BEE7),
                        ) {
                            Box(contentAlignment = Alignment.Center) { Text(uiState.characterName.take(1), color = Color.White) }
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(uiState.characterName, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Color(0xFF111111))
                            Text(
                                when {
                                    uiState.usingMock -> "模拟回复"
                                    BuildConfig.OLLAMA_ENABLED -> "Ollama 主机推理"
                                    else -> "本机推理"
                                },
                                fontSize = 12.sp,
                                color = Color(0xFF07C160),
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Surface(shape = RoundedCornerShape(12.dp), color = Color(0xFFFFE0E2)) {
                            Text(
                                "❤️ ${uiState.affectionScore}",
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                fontSize = 12.sp,
                                color = Color(0xFFD32F2F)
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = onNavigateToCharacterSelect) {
                        Icon(Icons.Default.Person, contentDescription = "选择角色", tint = Color(0xFF07C160))
                    }
                    IconButton(onClick = onNavigateToPurchase) {
                        Icon(Icons.Default.ShoppingCart, contentDescription = "购买角色", tint = Color.Gray)
                    }
                    IconButton(onClick = onNavigateToSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "设置", tint = Color.Gray)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFFF7F7F7))
            )
        },
        bottomBar = {
            ChatInputBar(
                characterName = uiState.characterName,
                inputText = inputText,
                onInputChanged = onInputChanged,
                onSend = onSend,
                onPickImage = onPickImage,
                voiceState = voiceState,
                onVoiceClick = onVoiceClick,
                onVoiceCancel = onVoiceCancel,
            )
        }
    ) { paddingValues ->
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFFEFEFEF))
                .padding(paddingValues)
                .padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(vertical = 16.dp)
        ) {
            items(uiState.messages, key = { it.id }) { msg ->
                when {
                    msg.isToolCall -> ToolCallCard(msg.text)
                    msg.isTyping && msg.text.isEmpty() -> TypingIndicatorBubble(uiState.characterName)
                    else -> ChatBubble(msg, uiState.characterName)
                }
            }
        }
    }
}

@Composable
fun ChatBubble(msg: ChatMessageUi, characterName: String = "顾晨") {
    val isUser = msg.isFromUser
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        if (!isUser) {
            Surface(shape = CircleShape, modifier = Modifier.size(40.dp), color = Color(0xFFE1BEE7)) {
                Box(contentAlignment = Alignment.Center) { Text(characterName.take(1), color = Color.White) }
            }
            Spacer(modifier = Modifier.width(8.dp))
        }

        Surface(
            shape = RoundedCornerShape(
                topStart = 16.dp, topEnd = 16.dp,
                bottomStart = if (isUser) 16.dp else 4.dp,
                bottomEnd = if (isUser) 4.dp else 16.dp
            ),
            color = if (isUser) Color(0xFF95EC69) else Color.White,
            modifier = Modifier.widthIn(max = 260.dp)
        ) {
            Text(
                text = msg.text,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                fontSize = 16.sp,
                color = Color(0xFF111111)
            )
        }

        if (isUser) {
            Spacer(modifier = Modifier.width(8.dp))
            Surface(shape = CircleShape, modifier = Modifier.size(40.dp), color = Color(0xFFB0BEC5)) {
                Box(contentAlignment = Alignment.Center) { Text("我", color = Color.White) }
            }
        }
    }
}

@Composable
fun TypingIndicatorBubble(characterName: String = "顾晨") {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Surface(shape = CircleShape, modifier = Modifier.size(40.dp), color = Color(0xFFE1BEE7)) {
            Box(contentAlignment = Alignment.Center) { Text(characterName.take(1), color = Color.White) }
        }
        Spacer(modifier = Modifier.width(8.dp))
        Surface(
            shape = RoundedCornerShape(16.dp, 16.dp, 16.dp, 4.dp),
            color = Color.White,
            modifier = Modifier.width(60.dp).height(40.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                DotAnimator(delay = 0)
                DotAnimator(delay = 150)
                DotAnimator(delay = 300)
            }
        }
    }
}

@Composable
fun DotAnimator(delay: Int) {
    val infiniteTransition = rememberInfiniteTransition()
    val alpha by infiniteTransition.animateFloat(
        initialValue = 0.3f, targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(600, delayMillis = delay, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        )
    )
    Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(Color.Gray.copy(alpha = alpha)))
}

@Composable
fun ToolCallCard(info: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
        Surface(shape = RoundedCornerShape(8.dp), color = Color.White.copy(alpha = 0.8f)) {
            Text(
                text = "✨ $info",
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                fontSize = 12.sp,
                color = Color.Gray
            )
        }
    }
}

@Composable
fun ChatInputBar(
    inputText: String,
    onInputChanged: (String) -> Unit,
    onSend: () -> Unit,
    onPickImage: () -> Unit,
    voiceState: VoiceRecognitionManager.State,
    onVoiceClick: () -> Unit,
    onVoiceCancel: () -> Unit,
    characterName: String = "顾晨",
) {
    val isRecording = voiceState is VoiceRecognitionManager.State.Recording
    val isRecognizing = voiceState is VoiceRecognitionManager.State.Recognizing
    val isDone = voiceState is VoiceRecognitionManager.State.Done
    val isError = voiceState is VoiceRecognitionManager.State.Error

    val micColor by animateColorAsState(
        targetValue = if (isRecording) Color(0xFFFF5252) else if (isError) Color(0xFFFF9800) else Color(0xFF757575),
        animationSpec = tween(300),
        label = "micColor"
    )

    // Pulse animation for recording state
    val pulseScale by rememberInfiniteTransition().animateFloat(
        initialValue = 1f,
        targetValue = if (isRecording) 1.15f else 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(600, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )

    Surface(color = Color(0xFFF7F7F7), shadowElevation = 4.dp) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TextField(
                value = inputText,
                onValueChange = onInputChanged,
                modifier = Modifier.weight(1f),
                placeholder = {
                    Text(
                        when {
                            isRecording -> "正在录音..."
                            isRecognizing -> "识别中..."
                            isDone -> "识别完成"
                            isError -> "识别失败"
                            else -> "跟${characterName}说些什么吧..."
                        },
                        color = Color.LightGray
                    )
                },
                shape = RoundedCornerShape(20.dp),
                colors = TextFieldDefaults.colors(
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                    focusedContainerColor = Color.White,
                    unfocusedContainerColor = Color.White
                ),
                maxLines = 4,
                enabled = !isRecording && !isRecognizing
            )

            Spacer(modifier = Modifier.width(8.dp))

            // Image button
            IconButton(
                onClick = onPickImage,
                enabled = !BuildConfig.OLLAMA_ENABLED,
                modifier = Modifier.size(48.dp)
            ) {
                Text("图", color = Color(0xFF757575), fontWeight = FontWeight.Bold)
            }

            Spacer(modifier = Modifier.width(4.dp))

            // Voice button
            if (isRecording || isRecognizing) {
                IconButton(
                    onClick = if (isRecording) onVoiceClick else onVoiceCancel,
                    modifier = Modifier.size(48.dp)
                ) {
                    if (isRecording) {
                        Box(
                            modifier = Modifier
                                .size((40 * pulseScale).dp)
                                .clip(CircleShape)
                                .background(micColor),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.Stop,
                                contentDescription = "停止录音",
                                tint = Color.White,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    } else {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp).semantics { contentDescription = "取消语音识别" },
                            color = Color(0xFF757575),
                            strokeWidth = 2.dp
                        )
                    }
                }
            } else {
                IconButton(
                    onClick = onVoiceClick,
                    enabled = BuildConfig.NATIVE_ENABLED,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        Icons.Default.Mic,
                        contentDescription = "语音输入",
                        tint = micColor,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.width(4.dp))

            Button(
                onClick = onSend,
                enabled = inputText.isNotBlank() && !isRecording && !isRecognizing,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF07C160)),
                shape = RoundedCornerShape(20.dp)
            ) {
                Text("发送", color = Color.White, fontWeight = FontWeight.Bold)
            }
        }
    }
}

private const val MAX_IMAGE_SIDE = 512

internal fun imageSampleSize(width: Int, height: Int): Int {
    require(width > 0 && height > 0) { "无效图片尺寸" }
    // BitmapFactory rounds down to a power of two. Round the requested sample
    // up first to cap decoded memory even on very large or panoramic images.
    var sample = 1
    while (sample.toLong() * MAX_IMAGE_SIDE < maxOf(width, height)) sample *= 2
    return sample
}

private suspend fun decodeToRgb(context: android.content.Context, uri: Uri): Triple<ByteArray, Int, Int> =
    withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val opts = BitmapFactory.Options().apply {
            inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
            inSampleSize = imageSampleSize(bounds.outWidth, bounds.outHeight)
        }
        val bmp = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw IllegalStateException("图片解码失败")
        try {
            val w = bmp.width
            val h = bmp.height
            require(w in 1..MAX_IMAGE_SIDE && h in 1..MAX_IMAGE_SIDE)
            val row = IntArray(w)
            val rgb = ByteArray(w * h * 3)
            var dst = 0
            for (y in 0 until h) {
                bmp.getPixels(row, 0, w, 0, y, w, 1)
                for (pixel in row) {
                    rgb[dst++] = (pixel shr 16).toByte()
                    rgb[dst++] = (pixel shr 8).toByte()
                    rgb[dst++] = pixel.toByte()
                }
            }
            Triple(rgb, w, h)
        } finally {
            bmp.recycle()
        }
    }

package com.esgmuhendislik.esgai

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.tts.UtteranceProgressListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.animation.core.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

private data class ChatLine(val role: String, val text: String)

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {
    private val modelDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // Engine and Conversation are created, used and closed on modelDispatcher.
    private var engine: Engine? = null
    private var conversation: Conversation? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var handsFreeRecognizer: SpeechRecognizer? = null
    private var handsFreeActive = false
    private var handsFreeResult: ((String) -> Unit)? = null
    private var handsFreeStatus: ((String) -> Unit)? = null

    private fun startHandsFreeListening(onResult: (String) -> Unit, onStatus: (String) -> Unit) {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { onStatus("Konuşma tanıma hizmeti bulunamadı."); return }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { onStatus("Mikrofon izni gerekiyor."); return }
        handsFreeActive = true
        handsFreeResult = onResult
        handsFreeStatus = onStatus
        if (handsFreeRecognizer == null) {
            handsFreeRecognizer = SpeechRecognizer.createSpeechRecognizer(this).also { recognizer ->
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) { handsFreeStatus?.invoke("Dinliyorum…") }
                    override fun onBeginningOfSpeech() { handsFreeStatus?.invoke("Seni dinliyorum…") }
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() { handsFreeStatus?.invoke("Konuşman algılandı…") }
                    override fun onError(error: Int) { if (handsFreeActive) Handler(Looper.getMainLooper()).postDelayed({ listenAgain() }, 650) }
                    override fun onResults(results: Bundle?) {
                        val spoken = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                        if (handsFreeActive && !spoken.isNullOrBlank()) handsFreeResult?.invoke(spoken)
                        else if (handsFreeActive) Handler(Looper.getMainLooper()).postDelayed({ listenAgain() }, 400)
                    }
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }
        }
        listenAgain()
    }

    private fun listenAgain() {
        if (!handsFreeActive) return
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1000L)
            }
            handsFreeRecognizer?.startListening(intent)
        } catch (_: Exception) { if (handsFreeActive) Handler(Looper.getMainLooper()).postDelayed({ listenAgain() }, 800) }
    }

    private fun stopHandsFreeListening() {
        handsFreeActive = false
        try { handsFreeRecognizer?.cancel() } catch (_: Exception) {}
        handsFreeStatus?.invoke("Otomatik dinleme kapalı.")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)
        setContent { ESGApp() }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true
            tts?.language = Locale("tr", "TR")
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { Handler(Looper.getMainLooper()).post { if (handsFreeActive) listenAgain() } }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { Handler(Looper.getMainLooper()).post { if (handsFreeActive) listenAgain() } }
            })
        }
    }

    @Composable
    private fun ESGApp() {
        val prefs = remember { getSharedPreferences("esg_ai", MODE_PRIVATE) }
        var assistantName by remember {
            mutableStateOf(prefs.getString("assistant_name", "ESG") ?: "ESG")
        }
        var showNameDialog by remember { mutableStateOf(false) }
        var modelReady by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }
        var status by remember { mutableStateOf("Başlamak için .litertlm model dosyanı seç.") }
        var input by remember { mutableStateOf("") }
        var speakReplies by remember { mutableStateOf(true) }
        var handsFreeEnabled by remember { mutableStateOf(false) }
        var aiMode by remember { mutableStateOf(prefs.getString("ai_mode", "offline") ?: "offline") }
        var onlineConfigured by remember { mutableStateOf(HybridAiClient.loadConfig(this@MainActivity) != null) }
        var showOnlineSettings by remember { mutableStateOf(false) }
        var endpoint by remember { mutableStateOf("https://api.openai.com/v1/chat/completions") }
        var onlineModel by remember { mutableStateOf("gpt-4o-mini") }
        var apiKey by remember { mutableStateOf("") }
        var selectedImage by remember { mutableStateOf<ByteArray?>(null) }
        var selectedImageMime by remember { mutableStateOf("image/jpeg") }

        val lines = remember {
            mutableStateListOf<ChatLine>().apply {
                addAll(readHistory(prefs))
            }
        }
        val listState = rememberLazyListState()

        fun persistHistory() {
            val array = JSONArray()
            lines.forEach { line ->
                array.put(JSONObject().put("role", line.role).put("text", line.text))
            }
            prefs.edit().putString("chat_history", array.toString()).apply()
        }

        fun sendPrompt(rawPrompt: String) {
            val prompt = rawPrompt.trim()
            if (prompt.isBlank() || busy) return
            if (if (aiMode == "offline") !modelReady else !onlineConfigured) {
                status = if (aiMode == "offline") "Önce yerel modeli yükle." else "Önce çevrimiçi bağlantıyı ayarla."
                return
            }
            val imageForRequest = selectedImage
            val mimeForRequest = selectedImageMime
            input = ""
            selectedImage = null
            lines.add(ChatLine("Sen", prompt + if (imageForRequest != null) " [Fotoğraf]" else ""))
            persistHistory()
            busy = true
            val replyIndex = lines.size
            lines.add(ChatLine(assistantName, "Yanıt hazırlanıyor..."))
            uiScope.launch {
                var queuedSpeech = false
                try {
                    val answer = if (aiMode == "online") {
                        val config = checkNotNull(HybridAiClient.loadConfig(this@MainActivity))
                        HybridAiClient.ask(config, prompt, imageForRequest, mimeForRequest)
                    } else if (imageForRequest != null) {
                        "Bu yerel model görüntü analizini desteklemiyor. Fotoğraf analizi için çevrimiçi mod kullan."
                    } else {
                        withContext(modelDispatcher) {
                            val output = StringBuilder()
                            checkNotNull(conversation).sendMessageAsync(prompt).collect { chunk -> output.append(chunk.toString()) }
                            output.toString()
                        }
                    }
                    lines[replyIndex] = ChatLine(assistantName, answer.ifBlank { "Yanıt alınamadı." })
                    persistHistory()
                    if (speakReplies && ttsReady && answer.isNotBlank()) {
                        queuedSpeech = true
                        tts?.speak(answer, TextToSpeech.QUEUE_FLUSH, null, "esg_ai_reply")
                    }
                } catch (error: Exception) {
                    lines[replyIndex] = ChatLine("Sistem", "Hata: ${error.message ?: "Yanıt alınamadı."}")
                    persistHistory()
                } finally {
                    busy = false
                    if (handsFreeEnabled && !queuedSpeech) Handler(Looper.getMainLooper()).postDelayed({ if (handsFreeActive) listenAgain() }, 500)
                }
            }
        }
        fun launchSpeech(launcher: androidx.activity.result.ActivityResultLauncher<Intent>) {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "ESG AI ile konuş")
            }
            if (SpeechRecognizer.isRecognitionAvailable(this@MainActivity)) {
                launcher.launch(intent)
            } else {
                status = "Telefonda konuşma tanıma hizmeti bulunamadı."
            }
        }

        val modelPicker = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri != null) {
                uiScope.launch {
                    status = "Model dosyası uygulama hafızasına aktarılıyor..."
                    modelReady = false
                    try {
                        val modelFile = File(filesDir, "assistant.litertlm")
                        contentResolver.openInputStream(uri)?.use { source ->
                            modelFile.outputStream().use { target -> source.copyTo(target) }
                        } ?: error("Seçilen dosya okunamadı.")

                        status = "Model yükleniyor. İlk açılış biraz sürebilir."
                        withContext(modelDispatcher) {
                            conversation?.close()
                            conversation = null
                            engine?.close()
                            engine = null

                            val newEngine = Engine(
                                EngineConfig(
                                    modelPath = modelFile.absolutePath,
                                    backend = Backend.CPU(),
                                    cacheDir = cacheDir.absolutePath
                                )
                            )
                            try {
                                newEngine.initialize()
                                val historyMessages = lines.mapNotNull { line ->
                                    when (line.role) {
                                        "Sen" -> Message.user(line.text)
                                        assistantName -> Message.model(line.text)
                                        else -> null
                                    }
                                }
                                val newConversation = newEngine.createConversation(
                                    ConversationConfig(
                                        systemInstruction = Contents.of(
                                            "Senin adın $assistantName. Türkçe konuş. " +
                                            "Açık, sade ve kısa yanıt ver. Kullanıcıya doğrudan yardımcı ol. " +
                                            "Bilmediğin bilgiyi uydurma."
                                        ),
                                        initialMessages = historyMessages
                                    )
                                )
                                engine = newEngine
                                conversation = newConversation
                            } catch (error: Exception) {
                                // Do not close an Engine whose initialize() failed.
                                throw error
                            }
                        }
                        modelReady = true
                        status = "Hazır. Model telefonda çalışıyor."
                    } catch (error: Exception) {
                        status = "Model yüklenemedi: ${error.message ?: "Bilinmeyen hata"}"
                    }
                }
            }
        }

        val imagePicker = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri != null) {
                try {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("Fotoğraf okunamadı.")
                    selectedImage = bytes
                    selectedImageMime = contentResolver.getType(uri) ?: "image/jpeg"
                    status = "Fotoğraf eklendi. Çevrimiçi modda analiz edebilirsin."
                } catch (error: Exception) {
                    status = "Fotoğraf açılamadı: ${error.message}"
                }
            }
        }

        val speechLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
            if (!spoken.isNullOrBlank()) input = spoken
        }

        val microphonePermission = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) launchSpeech(speechLauncher)
            else status = "Sesli giriş için mikrofon izni gerekiyor."
        }

        val handsFreePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                handsFreeEnabled = true
                startHandsFreeListening({ spoken -> sendPrompt(spoken) }, { message -> status = message })
            } else {
                handsFreeEnabled = false
                status = "Otomatik konuşma için mikrofon izni gerekiyor."
            }
        }

        MaterialTheme(
            colorScheme = darkColorScheme(
                primary = Color(0xFFFF650B),
                onPrimary = Color(0xFF071B2C),
                primaryContainer = Color(0xFF8D3A0B),
                onPrimaryContainer = Color.White,
                secondary = Color(0xFFFF9A55),
                onSecondary = Color(0xFF071B2C),
                background = Color(0xFF071B2C),
                onBackground = Color(0xFFF4F7FA),
                surface = Color(0xFF102B40),
                onSurface = Color(0xFFF4F7FA),
                surfaceVariant = Color(0xFF193B52),
                onSurfaceVariant = Color(0xFFB8C9D5),
                outline = Color(0xFF456176),
                error = Color(0xFFFF6B6B)
            )
        ) {
            Column(
                Modifier.fillMaxSize()
                    .background(Brush.verticalGradient(listOf(Color(0xFF071B2C), Color(0xFF0B263A), Color(0xFF071B2C))))
                    .padding(horizontal = 16.dp, vertical = 14.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_esg),
                        contentDescription = "ESG AI logosu",
                        modifier = Modifier.size(58.dp)
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "ESG AI",
                            color = Color.White,
                            fontSize = 27.sp,
                            fontWeight = FontWeight.ExtraBold
                        )
                        Text(
                            "E⚡G  •  AKILLI ASİSTAN",
                            color = Color(0xFFFF9A55),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 1.2.sp
                        )
                    }
                    TextButton(onClick = { showNameDialog = true }) {
                        Text("Asistan: $assistantName", color = Color.White)
                    }
                }

                Spacer(Modifier.height(12.dp))

                val pulseTransition = rememberInfiniteTransition(label = "voltaraPulse")
                val pulse by pulseTransition.animateFloat(
                    initialValue = 0.94f,
                    targetValue = 1.06f,
                    animationSpec = infiniteRepeatable(tween(1500), RepeatMode.Reverse),
                    label = "voltaraGlow"
                )

                Card(
                    shape = RoundedCornerShape(26.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF081827)),
                    elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth()
                            .background(Brush.verticalGradient(listOf(Color(0xFF102D45), Color(0xFF071522))))
                            .padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("VOLTARA", color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 3.sp)
                                Text("KİŞİSEL YAPAY ZEKÂ ASİSTANIN", color = Color(0xFF73D9FF), fontSize = 9.sp, letterSpacing = 1.4.sp)
                            }
                            Surface(color = Color(0xFF123B4D), shape = RoundedCornerShape(50)) {
                                Text(
                                    if (busy) "● DÜŞÜNÜYOR" else if (handsFreeEnabled) "● DİNLİYOR" else "● HAZIR",
                                    color = Color(0xFF71E6D0), fontSize = 10.sp, fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp)
                                )
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Box(
                            modifier = Modifier.size((184 * pulse).dp)
                                .background(
                                    Brush.radialGradient(listOf(Color(0x8842CFFF), Color(0x33318CFF), Color.Transparent)),
                                    CircleShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                Modifier.size(142.dp)
                                    .background(Brush.verticalGradient(listOf(Color(0xFF1C5474), Color(0xFF0B2036))), CircleShape)
                                    .padding(9.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Box(
                                    Modifier.size(112.dp, 128.dp)
                                        .background(Brush.verticalGradient(listOf(Color(0xFFE4C9B9), Color(0xFF9CB6C6))), RoundedCornerShape(58.dp, 58.dp, 46.dp, 46.dp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                                        Row(horizontalArrangement = Arrangement.spacedBy(27.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Box(Modifier.size(8.dp, 12.dp).background(Color(0xFF102A3B), CircleShape))
                                            Box(Modifier.size(8.dp, 12.dp).background(Color(0xFF102A3B), CircleShape))
                                        }
                                        Spacer(Modifier.height(19.dp))
                                        Box(
                                            Modifier.width(23.dp).height(if (busy) 12.dp else 5.dp)
                                                .background(Color(0xFF713D48), RoundedCornerShape(50))
                                        )
                                    }
                                }
                                Box(Modifier.size(150.dp).background(Color.Transparent, CircleShape))
                            }
                        }
                        Text(
                            when { busy -> "Yanıtını hazırlıyorum"; handsFreeEnabled -> "Seni dinliyorum"; else -> "Seninle konuşmaya hazırım" },
                            color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold
                        )
                        Text("Mikrofonu aç, VOLTARA ile konuşmaya başla", color = Color(0xFF9CB7C9), fontSize = 11.sp)
                    }
                }

                Spacer(Modifier.height(12.dp))

                Card(shape = RoundedCornerShape(20.dp), elevation = CardDefaults.cardElevation(defaultElevation = 5.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF102B40))) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Text(status, color = Color.White, fontSize = 13.sp)
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Button(onClick = { modelPicker.launch(arrayOf("*/*")) }) {
                                Text(if (modelReady) "Modeli değiştir" else "Model seç")
                            }
                            Spacer(Modifier.width(8.dp))
                            Text("Sesli yanıt", color = Color.White, fontSize = 12.sp)
                            Switch(checked = speakReplies, onCheckedChange = { speakReplies = it })
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Otomatik dinle ve gönder", color = Color.White, fontSize = 12.sp, modifier = Modifier.weight(1f))
                            Switch(checked = handsFreeEnabled, onCheckedChange = { enabled ->
                                if (enabled) {
                                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                                        handsFreeEnabled = true
                                        startHandsFreeListening({ spoken -> sendPrompt(spoken) }, { message -> status = message })
                                    } else handsFreePermission.launch(Manifest.permission.RECORD_AUDIO)
                                } else { handsFreeEnabled = false; stopHandsFreeListening() }
                            })
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF102B40))) {
                    Column(Modifier.fillMaxWidth().padding(10.dp)) {
                        Text("Yapay zekâ modu", color = Color.White, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { aiMode = "offline"; prefs.edit().putString("ai_mode", aiMode).apply() },
                                colors = ButtonDefaults.buttonColors(containerColor = if (aiMode == "offline") Color(0xFFFF650B) else Color(0xFF29465A)),
                                modifier = Modifier.weight(1f)
                            ) { Text("Çevrimdışı") }
                            Button(
                                onClick = { aiMode = "online"; prefs.edit().putString("ai_mode", aiMode).apply() },
                                colors = ButtonDefaults.buttonColors(containerColor = if (aiMode == "online") Color(0xFFFF650B) else Color(0xFF29465A)),
                                modifier = Modifier.weight(1f)
                            ) { Text("Çevrimiçi") }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (aiMode == "offline") { if (modelReady) "Yerel model hazır" else "Yerel model seçilmedi" }
                                else { if (onlineConfigured) "Çevrimiçi bağlantı ayarlı" else "API bağlantısı ayarlanmalı" },
                                color = Color.LightGray, modifier = Modifier.weight(1f), fontSize = 12.sp
                            )
                            TextButton(onClick = { showOnlineSettings = true }) {
                                Text("Bağlantı ayarları", color = Color(0xFFFF9A55))
                            }
                        }
                    }
                }

                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    state = listState,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (lines.isEmpty()) {
                        item {
                            Text(
                                "Merhaba! Önce bir .litertlm model dosyası seç. " +
                                    "Model yüklenince çevrimdışı sohbet başlayacak.",
                                color = Color.LightGray,
                                modifier = Modifier.padding(8.dp)
                            )
                        }
                    }
                    items(lines) { line ->
                        val isUser = line.role == "Sen"
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
                        ) {
                            Surface(
                                color = if (isUser) Color(0xFF8D3A0B) else Color(0xFF173B54),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth(0.88f)
                            ) {
                                Column(Modifier.padding(12.dp)) {
                                    Text(
                                        line.role,
                                        color = Color(0xFFFFB27C),
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(line.text, color = Color.White)
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                if (selectedImage != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("📷 Fotoğraf eklendi", color = Color(0xFFFFB27C), modifier = Modifier.weight(1f))
                        TextButton(onClick = { selectedImage = null }) { Text("Kaldır") }
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text("Mesajını yaz...") },
                        maxLines = 4
                    )
                    Spacer(Modifier.width(6.dp))
                    IconButton(onClick = { imagePicker.launch(arrayOf("image/*")) }) {
                        Text("📷", fontSize = 22.sp)
                    }
                    IconButton(onClick = {
                        if (ContextCompat.checkSelfPermission(
                                this@MainActivity,
                                Manifest.permission.RECORD_AUDIO
                            ) == PackageManager.PERMISSION_GRANTED
                        ) {
                            launchSpeech(speechLauncher)
                        } else {
                            microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }) {
                        Text("🎙", fontSize = 22.sp)
                    }
                    Button(
                        enabled = !busy && input.isNotBlank() && (if (aiMode == "offline") modelReady else onlineConfigured),
                        onClick = { sendPrompt(input) }
                    ) { Text("Gönder") }
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    TextButton(onClick = {
                        lines.clear()
                        persistHistory()
                        uiScope.launch {
                            withContext(modelDispatcher) {
                                conversation?.close()
                                conversation = engine?.createConversation(
                                    ConversationConfig(
                                        systemInstruction = Contents.of(
                                            "Senin adın $assistantName. Türkçe konuş. Açık, sade ve kısa yanıt ver."
                                        )
                                    )
                                )
                            }
                        }
                    }) {
                        Text("Sohbeti temizle", color = Color.LightGray)
                    }
                    TextButton(onClick = {
                        val lastReply = lines.lastOrNull { it.role != "Sen" }?.text
                        if (!lastReply.isNullOrBlank() && ttsReady) {
                            tts?.speak(lastReply, TextToSpeech.QUEUE_FLUSH, null, "esg_ai_manual")
                        }
                    }) {
                        Text("Son yanıtı oku", color = Color.LightGray)
                    }
                }
            }
        }

        if (showNameDialog) {
            var newName by remember { mutableStateOf(assistantName) }
            AlertDialog(
                onDismissRequest = { showNameDialog = false },
                title = { Text("Asistan adını değiştir") },
                text = {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it },
                        label = { Text("Asistan adı") }
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        assistantName = newName.trim().ifBlank { "ESG" }
                        prefs.edit().putString("assistant_name", assistantName).apply()
                        showNameDialog = false
                        status = "Ad kaydedildi. Yeni adın modele geçmesi için modeli yeniden yükle."
                    }) {
                        Text("Kaydet")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showNameDialog = false }) {
                        Text("Vazgeç")
                    }
                }
            )
        }

        if (showOnlineSettings) {
            AlertDialog(
                onDismissRequest = { showOnlineSettings = false },
                title = { Text("Çevrimiçi AI bağlantısı") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Kendi servis anahtarını gir. Kullanım ücretleri sağlayıcıya ait olabilir.", fontSize = 12.sp)
                        OutlinedTextField(value = endpoint, onValueChange = { endpoint = it }, label = { Text("HTTPS API adresi") }, singleLine = true)
                        OutlinedTextField(value = onlineModel, onValueChange = { onlineModel = it }, label = { Text("Model adı") }, singleLine = true)
                        OutlinedTextField(value = apiKey, onValueChange = { apiKey = it }, label = { Text("API anahtarı") }, singleLine = true)
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        try {
                            HybridAiClient.saveConfig(this@MainActivity, endpoint, onlineModel, apiKey)
                            onlineConfigured = true
                            apiKey = ""
                            showOnlineSettings = false
                            status = "Çevrimiçi bağlantı bilgileri güvenli şekilde kaydedildi."
                        } catch (error: Exception) {
                            status = "Ayar kaydedilemedi: ${error.message}"
                        }
                    }) { Text("Kaydet") }
                },
                dismissButton = {
                    Row {
                        TextButton(onClick = {
                            HybridAiClient.clearConfig(this@MainActivity)
                            onlineConfigured = false
                            apiKey = ""
                            showOnlineSettings = false
                            status = "Çevrimiçi bağlantı kaldırıldı."
                        }) { Text("Bağlantıyı sil") }
                        TextButton(onClick = { showOnlineSettings = false }) { Text("Kapat") }
                    }
                }
            )
        }
    }

    private fun readHistory(prefs: android.content.SharedPreferences): List<ChatLine> {
        return try {
            val raw = prefs.getString("chat_history", "[]") ?: "[]"
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                val role = item.optString("role")
                val text = item.optString("text")
                if (role.isNotBlank() && text.isNotBlank()) ChatLine(role, text) else null
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    override fun onDestroy() {
        uiScope.cancel()
        stopHandsFreeListening()
        handsFreeRecognizer?.destroy()
        handsFreeRecognizer = null
        tts?.stop()
        tts?.shutdown()
        runBlocking {
            withContext(modelDispatcher) {
                conversation?.close()
                conversation = null
                engine?.close()
                engine = null
            }
        }
        modelDispatcher.close()
        super.onDestroy()
    }
}

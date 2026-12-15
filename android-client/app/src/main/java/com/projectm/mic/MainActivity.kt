package com.projectm.mic

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

// Design System Tokens (Cinema Mobile Style)
object SonusTheme {
    val BackgroundDeep = Color(0xFF020203)
    val BackgroundElevated = Color(0xFF0A0A0C)
    val Surface = Color(0x1AFFFFFF)
    val PrimaryAccent = Color(0xFF00FFCC) // Neon Cyan
    val SecondaryAccent = Color(0xFF5E6AD2) // Indigo
    val ErrorAccent = Color(0xFFFF3366) // Neon Magenta
    val TextMuted = Color(0xFF8A8F98)
    val Border = Color(0x14FFFFFF)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = SonusTheme.PrimaryAccent,
                    background = SonusTheme.BackgroundDeep,
                    surface = SonusTheme.BackgroundElevated
                )
            ) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = SonusTheme.BackgroundDeep
                ) {
                    MainScreen(this)
                }
            }
        }
    }
}

@Composable
fun MainScreen(activity: ComponentActivity) {
    val sharedPref = remember(activity) {
        activity.getSharedPreferences("sonus_pref", Context.MODE_PRIVATE)
    }

    var portString by remember { mutableStateOf(sharedPref.getString("port", "47999") ?: "47999") }
    var isUsb by remember { mutableStateOf(sharedPref.getBoolean("is_usb", true)) }
    var localIp by remember { mutableStateOf("Fetching IP...") }

    val connectionState by AudioCaptureService.state
    val isRunning by AudioCaptureService.isServiceRunning
    val errorMessage by AudioCaptureService.errorMessage
    val pendingApproval by AudioCaptureService.pendingApproval
    val trustedPcCount by AudioCaptureService.trustedPcCount

    var hasMicPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        )
    }

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        hasMicPermission = ContextCompat.checkSelfPermission(
            activity,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    LaunchedEffect(Unit) {
        AudioCaptureService.refreshTrustedCount(activity)
        val missingPermissions = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missingPermissions.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missingPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missingPermissions.isNotEmpty()) {
            launcher.launch(missingPermissions.toTypedArray())
        }
    }

    // FIX: Re-fetch IP when state changes or mode changes
    LaunchedEffect(isRunning, isUsb) {
        if (isUsb) {
            localIp = "Localhost (USB)"
        } else {
            val ip = getLocalIpAddress()
            localIp = if (ip == "0.0.0.0" || ip == "No Wi-Fi") "No Wi-Fi" else ip
        }
    }

    LaunchedEffect(portString, isUsb) {
        sharedPref.edit().apply {
            putString("port", portString)
            putBoolean("is_usb", isUsb)
            apply()
        }
    }

    val statusColor = when (connectionState) {
        AudioCaptureService.ConnectionState.CONNECTED -> SonusTheme.PrimaryAccent
        AudioCaptureService.ConnectionState.CONNECTING -> Color(0xFFFFCC00)
        AudioCaptureService.ConnectionState.ERROR -> SonusTheme.ErrorAccent
        AudioCaptureService.ConnectionState.DISCONNECTED -> SonusTheme.TextMuted
    }

    Box(modifier = Modifier.fillMaxSize()) {
        // Ambient background blobs for depth
        AmbientBlobs(statusColor)

        val scrollState = rememberScrollState()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(scrollState)
                .padding(horizontal = 24.dp, vertical = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "SONUS",
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Black,
                        color = Color.White,
                        letterSpacing = 4.sp
                    )
                    Text(
                        text = "v1.1.0 Stable",
                        fontSize = 10.sp,
                        color = SonusTheme.TextMuted,
                        letterSpacing = 1.sp
                    )
                }
                Image(
                    painter = painterResource(id = R.drawable.ic_launcher_mic),
                    contentDescription = "Logo",
                    modifier = Modifier.size(40.dp)
                )
            }

            // Main Status Card (Glassmorphism)
            GlassCard(
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = when (connectionState) {
                            AudioCaptureService.ConnectionState.CONNECTED -> "SECURELY STREAMING"
                            AudioCaptureService.ConnectionState.CONNECTING -> "LISTENING FOR PC"
                            AudioCaptureService.ConnectionState.ERROR -> "SYSTEM ERROR"
                            AudioCaptureService.ConnectionState.DISCONNECTED -> if (isRunning) "WAITING..." else "SYSTEM READY"
                        },
                        color = statusColor,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 2.sp
                    )
                    
                    Spacer(modifier = Modifier.height(12.dp))
                    
                    Text(
                        text = if (isRunning || !isUsb) localIp else "OFFLINE",
                        color = Color.White,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Light,
                        textAlign = TextAlign.Center
                    )

                    if (connectionState == AudioCaptureService.ConnectionState.ERROR && errorMessage.isNotBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = errorMessage,
                            color = SonusTheme.ErrorAccent,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center
                        )
                    }

                    if (isRunning || (!isUsb && localIp != "No Wi-Fi")) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = if (isUsb) {
                                "USB tunnel managed automatically by Lampyris (port $portString)"
                            } else {
                                "Connect PC to $localIp:$portString"
                            },
                            color = SonusTheme.TextMuted,
                            fontSize = 11.sp,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = if (isUsb) {
                                "AUTO-TRUST VIA USB"
                            } else {
                                "FIRST WI-FI CONNECT PROMPTS ONCE"
                            },
                            color = SonusTheme.PrimaryAccent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.5.sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }

            // Mode Selector (Cinema Style)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .clip(RoundedCornerShape(28.dp))
                    .background(SonusTheme.BackgroundElevated)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                SelectorButton(
                    text = "USB (ADB)",
                    isSelected = isUsb,
                    onClick = { if (!isRunning) isUsb = true },
                    modifier = Modifier.weight(1f)
                )
                SelectorButton(
                    text = "WI-FI",
                    isSelected = !isUsb,
                    onClick = { if (!isRunning) isUsb = false },
                    modifier = Modifier.weight(1f)
                )
            }

            // Power Control
            Box(
                modifier = Modifier.padding(vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                if (isRunning && connectionState != AudioCaptureService.ConnectionState.ERROR) {
                    PowerPulse(statusColor)
                }

                val btnAnimateColor by animateColorAsState(
                    targetValue = if (isRunning) {
                        if (connectionState == AudioCaptureService.ConnectionState.ERROR) SonusTheme.ErrorAccent 
                        else statusColor
                    } else SonusTheme.BackgroundElevated,
                    animationSpec = tween(500),
                    label = "btn"
                )

                val stopTextColor = if (connectionState == AudioCaptureService.ConnectionState.ERROR) {
                    Color.White
                } else {
                    SonusTheme.BackgroundDeep
                }

                Surface(
                    modifier = Modifier
                        .size(120.dp)
                        .clip(CircleShape)
                        .clickable {
                            if (!hasMicPermission) {
                                Toast.makeText(activity, "Mic permission required", Toast.LENGTH_SHORT).show()
                                return@clickable
                            }
                            if (isRunning) {
                                AudioCaptureService.stopService(activity)
                            } else {
                                val parsedPort = portString.toIntOrNull()
                                val port = if (parsedPort != null && parsedPort in 1..65535) {
                                    parsedPort
                                } else {
                                    portString = "47999"
                                    Toast.makeText(activity, "Invalid port; reset to 47999", Toast.LENGTH_SHORT).show()
                                    47999
                                }
                                AudioCaptureService.startService(activity, port, isUsb)
                            }
                        },
                    color = btnAnimateColor,
                    border = BorderStroke(4.dp, if (isRunning) Color.White.copy(alpha = 0.25f) else SonusTheme.Border),
                    shape = CircleShape,
                    shadowElevation = 8.dp
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = if (isRunning) "STOP" else "START",
                            color = if (isRunning) stopTextColor else SonusTheme.PrimaryAccent,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Black,
                            letterSpacing = 2.sp
                        )
                    }
                }
            }

            // Settings Bottom Area
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "PORT CONFIGURATION",
                    color = SonusTheme.TextMuted,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.sp,
                    modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
                )
                OutlinedTextField(
                    value = portString,
                    onValueChange = { input ->
                        portString = input.filter { it.isDigit() }.take(5)
                    },
                    placeholder = { Text("47999") },
                    singleLine = true,
                    enabled = !isRunning,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = SonusTheme.PrimaryAccent,
                        unfocusedBorderColor = SonusTheme.Border,
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        cursorColor = SonusTheme.PrimaryAccent,
                        focusedContainerColor = SonusTheme.BackgroundElevated,
                        unfocusedContainerColor = SonusTheme.BackgroundElevated
                    )
                )
            }
            
            if (trustedPcCount > 0 && !isRunning) {
                TextButton(
                    onClick = {
                        AudioCaptureService.clearTrustedPcs(activity)
                        Toast.makeText(activity, "Trusted PCs cleared", Toast.LENGTH_SHORT).show()
                    }
                ) {
                    Text(
                        text = "FORGET $trustedPcCount TRUSTED ${if (trustedPcCount == 1) "PC" else "PCS"}",
                        color = SonusTheme.ErrorAccent,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )
                }
            }

            Text(
                text = "48kHz • 16-bit PCM • Mono • mTLS 1.3",
                fontSize = 10.sp,
                color = SonusTheme.TextMuted.copy(alpha = 0.75f),
                modifier = Modifier.padding(bottom = 8.dp)
            )
        }

        // One-tap Wi-Fi approval dialog for first-time PC certificates
        pendingApproval?.let { request ->
            AlertDialog(
                onDismissRequest = { request.deny() },
                containerColor = SonusTheme.BackgroundElevated,
                titleContentColor = Color.White,
                textContentColor = Color.White,
                shape = RoundedCornerShape(20.dp),
                title = {
                    Text(
                        text = "Allow PC Connection?",
                        fontWeight = FontWeight.Bold,
                        fontSize = 18.sp
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "A PC at ${request.peerIp} wants to use your microphone over Wi-Fi.",
                            color = Color.White.copy(alpha = 0.9f),
                            fontSize = 14.sp
                        )
                        Text(
                            text = "PC ID: ${request.shortFingerprint}",
                            color = SonusTheme.PrimaryAccent,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 1.5.sp,
                            fontSize = 13.sp
                        )
                        Text(
                            text = "Once allowed, this PC is remembered automatically.",
                            color = SonusTheme.TextMuted,
                            fontSize = 12.sp
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { request.approve() },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SonusTheme.PrimaryAccent,
                            contentColor = SonusTheme.BackgroundDeep
                        ),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("ALLOW & REMEMBER", fontWeight = FontWeight.Black)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { request.deny() }) {
                        Text("DENY", color = SonusTheme.ErrorAccent, fontWeight = FontWeight.Bold)
                    }
                }
            )
        }
    }
}

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = modifier,
        color = SonusTheme.Surface,
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(1.dp, SonusTheme.Border)
    ) {
        content()
    }
}

@Composable
fun SelectorButton(
    text: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bgColor by animateColorAsState(
        targetValue = if (isSelected) SonusTheme.Surface else Color.Transparent,
        animationSpec = tween(300),
        label = "bg"
    )
    val textColor by animateColorAsState(
        targetValue = if (isSelected) Color.White else SonusTheme.TextMuted,
        animationSpec = tween(300),
        label = "text"
    )

    Box(
        modifier = modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(24.dp))
            .background(bgColor)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = textColor,
            fontSize = 12.sp,
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
            letterSpacing = 1.sp
        )
    }
}

@Composable
fun PowerPulse(color: Color) {
    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val scale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.6f,
        animationSpec = infiniteRepeatable(
            animation = tween(2000, easing = LinearOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "scale"
    )
    val alpha by infiniteTransition.animateFloat(
        initialValue = 0.5f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = tween(2000, easing = LinearOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "alpha"
    )
    
    Box(
        modifier = Modifier
            .size(120.dp)
            .scale(scale)
            .clip(CircleShape)
            .background(color.copy(alpha = alpha))
    )
}

@Composable
fun AmbientBlobs(statusColor: Color) {
    // Modifier.blur requires Android 12+ (API 31); skip on older versions to avoid sharp unblurred circles.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return

    val infiniteTransition = rememberInfiniteTransition(label = "blobs")
    val offX by infiniteTransition.animateFloat(
        initialValue = -50f,
        targetValue = 50f,
        animationSpec = infiniteRepeatable(
            animation = tween(8000, easing = LinearOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "x"
    )
    
    Box(modifier = Modifier.fillMaxSize().blur(80.dp)) {
        Box(
            modifier = Modifier
                .size(300.dp)
                .offset(x = offX.dp, y = (-100).dp)
                .background(SonusTheme.SecondaryAccent.copy(alpha = 0.15f), CircleShape)
        )
        Box(
            modifier = Modifier
                .size(250.dp)
                .align(Alignment.BottomEnd)
                .offset(x = (50 - offX).dp, y = 100.dp)
                .background(statusColor.copy(alpha = 0.1f), CircleShape)
        )
    }
}

fun getLocalIpAddress(): String {
    try {
        val interfaces = java.net.NetworkInterface.getNetworkInterfaces()
        while (interfaces.hasMoreElements()) {
            val networkInterface = interfaces.nextElement()
            // Ignore loopback, down, or virtual interfaces
            if (networkInterface.isLoopback || !networkInterface.isUp) continue
            
            val addresses = networkInterface.inetAddresses
            while (addresses.hasMoreElements()) {
                val addr = addresses.nextElement()
                // Only return IPv4 addresses
                if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                    return addr.hostAddress ?: continue
                }
            }
        }
        return "No Wi-Fi"
    } catch (e: Exception) {
        return "Unknown IP"
    }
}

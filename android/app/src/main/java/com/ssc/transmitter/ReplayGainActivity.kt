package com.ssc.transmitter

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class ReplayGainActivity : AppCompatActivity() {
    private fun hideSystemNavigationBar() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.navigationBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hideSystemNavigationBar()
        val prefs = getSharedPreferences("ssc_transmitter", MODE_PRIVATE)
        val initialEnabled = prefs.getBoolean("replayGainEnabled", true)
        val lime = Color(0xFFB8F36B)
        val muted = Color(0xFF9AA1AD)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                primary = lime, background = Color(0xFF0D0F12),
                surface = Color(0xFF171A20)
            )) {
                var enabled by remember { mutableStateOf(initialEnabled) }
                Column(
                    Modifier.fillMaxSize().background(Color(0xFF0D0F12))
                        .padding(horizontal = 20.dp, vertical = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text("PLAYBACK LEVELS", color = lime, fontSize = 10.sp,
                        fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
                    Text("ReplayGain", color = Color(0xFFF2F3F5),
                        fontSize = 28.sp, fontWeight = FontWeight.Bold)
                    Text("Automatically adjusts playback level using ReplayGain metadata embedded in supported music files.",
                        color = muted, fontSize = 13.sp, lineHeight = 19.sp)
                    Surface(
                        color = Color(0xFF171A20),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("Apply track gain", color = Color(0xFFF2F3F5),
                                    fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    if (enabled) "Track ReplayGain values are applied when available."
                                    else "Original track levels are used without ReplayGain adjustment.",
                                    color = muted, fontSize = 12.sp, lineHeight = 17.sp
                                )
                            }
                            Switch(
                                checked = enabled,
                                onCheckedChange = {
                                    enabled = it
                                    prefs.edit().putBoolean("replayGainEnabled", it).apply()
                                }
                            )
                        }
                    }
                    Surface(color = Color(0xFF171A20), shape = RoundedCornerShape(14.dp)) {
                        Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("HOW IT WORKS", color = lime, fontSize = 10.sp,
                                fontWeight = FontWeight.Bold, letterSpacing = 1.1.sp)
                            Text("NSSC reads each track's ReplayGain value and applies the corresponding gain before SSC encoding. Files without ReplayGain metadata play at their normal level.",
                                color = muted, fontSize = 12.sp, lineHeight = 18.sp)
                            Text("This setting affects playback immediately when you return to the player.",
                                color = muted, fontSize = 12.sp, lineHeight = 18.sp)
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Button(
                        onClick = { finish() },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = lime, contentColor = Color(0xFF17200D)
                        ),
                        shape = RoundedCornerShape(14.dp)
                    ) { Text("Done", fontWeight = FontWeight.SemiBold) }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemNavigationBar()
    }
}

package com.ssc.transmitter

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class AudioDspActivity : AppCompatActivity() {
    private fun hideSystemNavigationBar() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.navigationBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }


    private val app get() = application as SscApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hideSystemNavigationBar()
        val initialDsp = AudioDspStore.activeId(this)
        val initialHrtf = HrtfStore.activeId(this)
        setContent {
            val lime = Color(0xFFB8F36B)
            val muted = Color(0xFF9AA1AD)
            MaterialTheme(colorScheme = darkColorScheme(primary = lime, background = Color(0xFF0D0F12), surface = Color(0xFF171A20))) {
                var activeDsp by remember { mutableStateOf(initialDsp) }
                var activeHrtf by remember { mutableStateOf(initialHrtf) }
                Column(Modifier.fillMaxSize().background(Color(0xFF0D0F12)).verticalScroll(rememberScrollState()).padding(18.dp)) {
                    Text("NSSC AUDIO ENGINE", color = lime, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
                    Text("Audio effects", color = Color(0xFFF2F3F5), fontSize = 27.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    Text("Optional real-time processing before SSC encoding. Each stage can be bypassed independently.", color = muted, fontSize = 12.sp, lineHeight = 17.sp)

                    Spacer(Modifier.height(22.dp))
                    Text("STEREO DSP", color = lime, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp)
                    Spacer(Modifier.height(9.dp))
                    AudioDspPresets.all.forEach { preset ->
                        val selected = activeDsp == preset.id
                        Surface(
                            color = if (selected) Color(0xFF202A1B) else Color(0xFF171A20),
                            shape = RoundedCornerShape(14.dp),
                            border = if (selected) androidx.compose.foundation.BorderStroke(1.dp, lime.copy(alpha = 0.7f)) else null,
                            modifier = Modifier.fillMaxWidth().padding(bottom = 9.dp).clickable {
                                activeDsp = preset.id
                                AudioDspStore.setActive(this@AudioDspActivity, preset.id)
                                app.player.dspProcessor = AudioDspStore.load(this@AudioDspActivity, app.player.targetRate)
                                app.player.dspProcessor?.reset()
                                app.logBus.log("Audio DSP preset: ${preset.title}")
                            }
                        ) {
                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(preset.title, color = Color(0xFFF2F3F5), fontWeight = FontWeight.SemiBold)
                                    Text(preset.description, color = muted, fontSize = 11.sp, lineHeight = 15.sp)
                                }
                                if (selected) Text("ACTIVE", color = lime, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }

                    Spacer(Modifier.height(20.dp))
                    Text("BINAURAL HRTF", color = lime, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp)
                    Spacer(Modifier.height(5.dp))
                    Text("Virtualises the left and right stereo channels as speakers placed around you, using interaural delay, head-shadow filtering and pinna-like spectral shaping.", color = muted, fontSize = 12.sp, lineHeight = 17.sp)
                    Spacer(Modifier.height(10.dp))
                    HrtfPresets.all.forEach { preset ->
                        val selected = activeHrtf == preset.id
                        Surface(
                            color = if (selected) Color(0xFF202A1B) else Color(0xFF171A20),
                            shape = RoundedCornerShape(14.dp),
                            border = if (selected) androidx.compose.foundation.BorderStroke(1.dp, lime.copy(alpha = 0.7f)) else null,
                            modifier = Modifier.fillMaxWidth().padding(bottom = 9.dp).clickable {
                                activeHrtf = preset.id
                                HrtfStore.setActive(this@AudioDspActivity, preset.id)
                                app.player.hrtfProcessor = HrtfStore.load(this@AudioDspActivity, app.player.targetRate)
                                app.logBus.log("HRTF profile: ${preset.title} (virtual speaker angle ±${preset.speakerAngleDegrees.toInt()}°)")
                            }
                        ) {
                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(preset.title, color = Color(0xFFF2F3F5), fontWeight = FontWeight.SemiBold)
                                    Text(preset.description, color = muted, fontSize = 11.sp, lineHeight = 15.sp)
                                }
                                if (selected) Text("ACTIVE", color = lime, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    Text("HRTF currently uses a generic analytical head model, not a personalised measured SOFA profile. It is optional, has no head tracking, and may colour the sound; switch it Off for an exact bypass.", color = Color(0xFF7D8794), fontSize = 11.sp, lineHeight = 16.sp)
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = { finish() }, modifier = Modifier.align(Alignment.End)) { Text("Done") }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        hideSystemNavigationBar()
    }

}

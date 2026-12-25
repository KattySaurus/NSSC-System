package com.ssc.transmitter

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

/** Import-only PEQ manager. Individual filter editing is intentionally absent. */
class PeqActivity : AppCompatActivity() {
    private fun hideSystemNavigationBar() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.navigationBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }


    private val app get() = applicationContext as SscApp
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importPreset(uri)
    }
    private var profiles by mutableStateOf(emptyList<PeqProfile>())
    private var activeName by mutableStateOf<String?>(null)
    private var enabled by mutableStateOf(true)
    private var status by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hideSystemNavigationBar()
        reload()
        setContent {
            val colors = darkColorScheme(
                primary = Color(0xFFB8F36B),
                onPrimary = Color(0xFF17200D),
                background = Color(0xFF0D0F12),
                surface = Color(0xFF171A20),
                surfaceVariant = Color(0xFF222630),
                onBackground = Color(0xFFF2F3F5),
                onSurface = Color(0xFFF2F3F5),
                onSurfaceVariant = Color(0xFF9AA1AD)
            )
            MaterialTheme(colorScheme = colors) {
                PeqManagerScreen(
                    profiles = profiles,
                    activeName = activeName,
                    enabled = enabled,
                    status = status,
                    onEnabledChange = {
                        enabled = it
                        PeqStore.setEnabled(this, it)
                        applyActive()
                    },
                    onImport = { picker.launch(arrayOf("application/json", "text/plain", "*/*")) },
                    onActivate = { name ->
                        PeqStore.setActive(this, name)
                        reload()
                        applyActive()
                    },
                    onDelete = ::deletePreset,
                    onClose = ::finish
                )
            }
        }
    }

    private fun reload() {
        profiles = PeqStore.profiles(this)
        activeName = PeqStore.activeName(this)
        enabled = PeqStore.enabled(this)
    }

    private fun importPreset(uri: Uri) {
        try {
            val name = displayName(uri)
            val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (ext !in setOf("json", "txt"))
                throw IllegalArgumentException("Choose a Poweramp .json or Equalizer APO .txt preset.")
            val body = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                ?: throw IllegalArgumentException("Could not read the selected file.")
            val imported = PeqParser.parse(name, body)
            val updated = PeqStore.profiles(this).toMutableList()
            val names = ArrayList<String>()
            imported.forEach { preset ->
                var unique = preset.name
                var suffix = 2
                while (updated.any { it.name.equals(unique, true) }) {
                    unique = "${preset.name} (${suffix++})"
                }
                updated.add(preset.copy(name = unique))
                names.add(unique)
            }
            PeqStore.saveProfiles(this, updated)
            if (PeqStore.activeName(this) == null && names.isNotEmpty())
                PeqStore.setActive(this, names.first())
            reload()
            applyActive()
            status = "Imported ${names.size} preset(s): ${names.joinToString(", ")}"
            Toast.makeText(this, "Imported ${names.size} preset(s)", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            status = "Import failed: ${e.message ?: e.javaClass.simpleName}"
            Toast.makeText(this, status, Toast.LENGTH_LONG).show()
        }
    }

    private fun displayName(uri: Uri): String =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (i >= 0 && c.moveToFirst()) c.getString(i) else null
        } ?: (uri.lastPathSegment ?: "preset")

    private fun deletePreset(name: String) {
        PeqStore.saveProfiles(this, profiles.filterNot { it.name == name })
        if (activeName == name) PeqStore.setActive(this, null)
        reload()
        applyActive()
        status = "Deleted $name"
    }

    private fun applyActive() {
        app.player.peqProcessor = PeqStore.loadActiveProcessor(this, app.player.targetRate)
        app.logBus.log("PEQ: ${if (app.player.peqProcessor == null) "disabled" else "active preset '${PeqStore.activeName(this)}'"}")
    }

    override fun onResume() {
        super.onResume()
        hideSystemNavigationBar()
    }
}

@Composable
private fun PeqManagerScreen(
    profiles: List<PeqProfile>,
    activeName: String?,
    enabled: Boolean,
    status: String,
    onEnabledChange: (Boolean) -> Unit,
    onImport: () -> Unit,
    onActivate: (String) -> Unit,
    onDelete: (String) -> Unit,
    onClose: () -> Unit
) {
    var deleteTarget by remember { mutableStateOf<String?>(null) }
    Column(
        Modifier.fillMaxSize().background(Color(0xFF0D0F12))
            .padding(horizontal = 18.dp, vertical = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("PARAMETRIC EQ", color = Color(0xFFB8F36B),
                    fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.4.sp)
                Text("Presets", fontSize = 27.sp, fontWeight = FontWeight.Bold,
                    color = Color(0xFFF2F3F5))
            }
            IconButton(onClick = onClose) {
                Icon(Icons.Rounded.Close, contentDescription = "Close",
                    tint = Color(0xFF9AA1AD))
            }
        }
        Spacer(Modifier.height(8.dp))
        Surface(
            color = Color(0xFF171A20),
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Equaliser processing", fontWeight = FontWeight.SemiBold)
                        Text(if (enabled) "Active preset is applied to playback" else "Processing bypassed",
                            color = Color(0xFF9AA1AD), fontSize = 12.sp)
                    }
                    Switch(checked = enabled, onCheckedChange = onEnabledChange)
                }
                Spacer(Modifier.height(8.dp))
                HorizontalDivider(color = Color(0xFF303640))
                Spacer(Modifier.height(9.dp))
                Text("IMPORT ONLY", color = Color(0xFFB8F36B),
                    fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                Spacer(Modifier.height(4.dp))
                Text("Poweramp Equalizer .json and Equalizer APO .txt presets. Supports PK, LS/LSC and HS/HSC filters. Filter editing and band sliders are not available.",
                    color = Color(0xFF9AA1AD), fontSize = 12.sp, lineHeight = 17.sp)
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = onImport,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFB8F36B),
                        contentColor = Color(0xFF17200D)
                    )
                ) {
                    Icon(Icons.Rounded.FileUpload, null)
                    Spacer(Modifier.width(8.dp))
                    Text("Import preset", fontWeight = FontWeight.Bold)
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("YOUR PRESETS", color = Color(0xFF9AA1AD),
                fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp)
            Spacer(Modifier.weight(1f))
            Text("${profiles.size}", color = Color(0xFFB8F36B),
                fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(8.dp))
        if (profiles.isEmpty()) {
            Surface(color = Color(0xFF171A20), shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Rounded.Equalizer, null, tint = Color(0xFF59616E),
                        modifier = Modifier.size(34.dp))
                    Spacer(Modifier.height(8.dp))
                    Text("No presets yet", fontWeight = FontWeight.SemiBold)
                    Text("Import a supported preset file to get started.",
                        color = Color(0xFF9AA1AD), fontSize = 12.sp)
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                items(profiles, key = { it.name }) { preset ->
                    val active = preset.name == activeName
                    Surface(
                        color = if (active) Color(0xFF202A1B) else Color(0xFF171A20),
                        shape = RoundedCornerShape(15.dp),
                        border = if (active) androidx.compose.foundation.BorderStroke(
                            1.dp, Color(0xFFB8F36B).copy(alpha = 0.65f)) else null,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(13.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(preset.name, fontWeight = FontWeight.SemiBold,
                                        maxLines = 1, color = Color(0xFFF2F3F5))
                                    Text("${preset.filters.size} filters  ·  ${"%.1f".format(preset.preampDb)} dB preamp",
                                        color = Color(0xFF9AA1AD), fontSize = 11.sp)
                                }
                                if (active) {
                                    Surface(color = Color(0xFFB8F36B), shape = RoundedCornerShape(50)) {
                                        Text("ACTIVE", color = Color(0xFF17200D),
                                            fontSize = 9.sp, fontWeight = FontWeight.Black,
                                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp))
                                    }
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(
                                    onClick = { onActivate(preset.name) },
                                    modifier = Modifier.weight(1f),
                                    enabled = !active,
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        contentColor = Color(0xFFB8F36B),
                                        disabledContentColor = Color(0xFF9AA1AD)
                                    )
                                ) {
                                    Icon(Icons.Rounded.CheckCircle, null, modifier = Modifier.size(17.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(if (active) "Selected" else "Use preset")
                                }
                                OutlinedButton(
                                    onClick = { deleteTarget = preset.name },
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.outlinedButtonColors(
                                        contentColor = Color(0xFFCF8F8F))
                                ) {
                                    Icon(Icons.Rounded.DeleteOutline, null, modifier = Modifier.size(17.dp))
                                    Spacer(Modifier.width(5.dp))
                                    Text("Delete")
                                }
                            }
                        }
                    }
                }
            }
        }
        if (status.isNotBlank()) {
            Text(status, color = Color(0xFF9AA1AD), fontSize = 11.sp,
                modifier = Modifier.fillMaxWidth().padding(vertical = 7.dp))
        }
        if (profiles.isEmpty()) Spacer(Modifier.weight(1f))
        Text("Changes apply to the active playback pipeline.",
            color = Color(0xFF69717D), fontSize = 10.sp,
            modifier = Modifier.padding(top = 7.dp))
    }
    if (deleteTarget != null) {
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete preset?") },
            text = { Text("Delete '${deleteTarget}' from your preset library?") },
            confirmButton = {
                TextButton(onClick = {
                    val target = deleteTarget ?: return@TextButton
                    deleteTarget = null
                    onDelete(target)
                }) { Text("Delete", color = Color(0xFFCF8F8F)) }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("Cancel") }
            },
            containerColor = Color(0xFF222630),
            titleContentColor = Color(0xFFF2F3F5),
            textContentColor = Color(0xFF9AA1AD)
        )
    }

}

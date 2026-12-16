package hu.parkradar

import android.media.AudioManager
import android.media.ToneGenerator
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

// Sávok a autótól kifelé: piros (legközelebb) ... zöld (legtávolabb)
private val BAR_COLORS = listOf(
    Color(0xFFE53935), // piros
    Color(0xFFFF7043), // narancsvörös
    Color(0xFFFFA726), // narancs
    Color(0xFFFFEE58), // sárga
    Color(0xFF66BB6A)  // zöld
)
private val BAR_OFF = Color(0xFF2A2A2A)

/** 0 = szabad, 1..5 = egyre közelebb. */
fun levelFor(state: RadarState): Int {
    if (state.status != ConnStatus.CONNECTED) return 0
    if (state.tooClose) return 5
    val cm = (state.distanceMm ?: return 0) / 10
    return when {
        cm <= 30 -> 5
        cm <= 60 -> 4
        cm <= 100 -> 3
        cm <= 150 -> 2
        cm <= 200 -> 1
        else -> 0
    }
}

private fun statusText(s: ConnStatus) = when (s) {
    ConnStatus.IDLE -> "Indítás..."
    ConnStatus.BT_OFF -> "A Bluetooth ki van kapcsolva"
    ConnStatus.SCANNING -> "Keresem az érzékelőt..."
    ConnStatus.CONNECTING -> "Csatlakozás..."
    ConnStatus.CONNECTED -> "Csatlakoztatva"
}

@Composable
private fun BeepEffect(level: Int, enabled: Boolean) {
    val tone = remember { ToneGenerator(AudioManager.STREAM_MUSIC, 100) }
    DisposableEffect(Unit) { onDispose { tone.release() } }

    // A kulcs a szint (nem a nyers távolság), így a ritmus nem nullázódik minden mérésnél.
    LaunchedEffect(level, enabled) {
        if (!enabled || level == 0) return@LaunchedEffect
        val (beepMs, periodMs) = when (level) {
            1 -> 100 to 900
            2 -> 100 to 600
            3 -> 100 to 380
            4 -> 100 to 220
            else -> 250 to 200   // gyakorlatilag folyamatos hang
        }
        while (true) {
            tone.startTone(ToneGenerator.TONE_DTMF_1, beepMs)
            delay(periodMs.toLong())
        }
    }
}

@Composable
fun RadarScreen(state: RadarState, onRetry: () -> Unit) {
    val level = levelFor(state)
    var soundOn by remember { mutableStateOf(true) }
    BeepEffect(level, soundOn)

    val cm = state.distanceMm?.let { it / 10 }
    val mainText: String
    val mainColor: Color
    when {
        state.status != ConnStatus.CONNECTED -> { mainText = "--"; mainColor = Color.Gray }
        state.tooClose -> { mainText = "TÚL KÖZEL!"; mainColor = BAR_COLORS[0] }
        cm == null -> { mainText = "Szabad"; mainColor = BAR_COLORS[4] }
        else -> { mainText = "$cm cm"; mainColor = if (level == 0) BAR_COLORS[4] else BAR_COLORS[5 - level] }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        Text(statusText(state.status), color = Color.Gray, fontSize = 16.sp)

        // Autó + sávok mögötte
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                Modifier.width(160.dp).height(70.dp)
                    .background(Color(0xFF424242), RoundedCornerShape(18.dp))
            )
            Spacer(Modifier.height(14.dp))
            for (i in 0..4) {
                val lit = level >= 5 - i
                Box(
                    Modifier.padding(vertical = 6.dp)
                        .width((150 + i * 28).dp).height(26.dp)
                        .background(if (lit) BAR_COLORS[i] else BAR_OFF, RoundedCornerShape(13.dp))
                )
            }
        }

        Text(mainText, color = mainColor, fontSize = 56.sp, fontWeight = FontWeight.Bold)

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = { soundOn = !soundOn }) {
                Text(if (soundOn) "Hang: BE" else "Hang: KI")
            }
            if (state.status == ConnStatus.BT_OFF) {
                Button(onClick = onRetry) { Text("Újrapróbálás") }
            }
        }
    }
}

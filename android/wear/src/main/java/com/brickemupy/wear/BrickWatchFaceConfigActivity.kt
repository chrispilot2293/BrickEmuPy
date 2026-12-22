package com.brickemupy.wear

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text

/**
 * Watch Face Customize Activity launched when the user taps "Customize" on the BrickEmuPy Watch Face.
 * Lets the user choose the inverted AMOLED AOD pixel color (Pure White, Selected LCD Color, Cyan,
 * Mint, Amber, Pink), toggle Full-Screen LCD vs Shell, mute watch audio, or launch the full app.
 */
class BrickWatchFaceConfigActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = WearSyncedStore(applicationContext)

        setContent {
            MaterialTheme {
                var aodColorId by remember { mutableStateOf(store.watchFaceAodColorId) }
                var fullScreenLcd by remember { mutableStateOf(store.watchFaceFullScreenLcd) }
                var muted by remember { mutableStateOf(store.audioMuted) }

                ScalingLazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    item {
                        Text(
                            text = "BrickEmuPy Watch Face",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF8FF7E4),
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    item {
                        Button(
                            onClick = { aodColorId = store.cycleWatchFaceAodColor() },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "AOD Pixels: ${store.aodColorDisplayName(aodColorId)}",
                                fontSize = 11.sp
                            )
                        }
                    }
                    item {
                        FilledTonalButton(
                            onClick = {
                                fullScreenLcd = !fullScreenLcd
                                store.watchFaceFullScreenLcd = fullScreenLcd
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = if (fullScreenLcd) "Display: Full-Screen LCD" else "Display: Device Shell",
                                fontSize = 11.sp
                            )
                        }
                    }
                    item {
                        FilledTonalButton(
                            onClick = {
                                muted = !muted
                                store.audioMuted = muted
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = if (muted) "Watch Audio: Muted" else "Watch Audio: On",
                                fontSize = 11.sp
                            )
                        }
                    }
                    item {
                        FilledTonalButton(
                            onClick = {
                                startActivity(
                                    Intent(this@BrickWatchFaceConfigActivity, WearMainActivity::class.java).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                    }
                                )
                                finish()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Open Full App", fontSize = 11.sp)
                        }
                    }
                    item {
                        Button(
                            onClick = { finish() },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Done", fontSize = 11.sp)
                        }
                    }
                }
            }
        }
    }
}

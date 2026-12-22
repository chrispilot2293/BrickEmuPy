package com.brickemupy.wear

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.data.SmallImage
import androidx.wear.watchface.complications.data.SmallImageComplicationData
import androidx.wear.watchface.complications.data.SmallImageType
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import com.brickemupy.android.model.ControlDefaults
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

object BrickComplicationRefresher {
    fun requestLcdRefresh(context: Context) {
        runCatching {
            ComplicationDataSourceUpdateRequester.create(
                context.applicationContext,
                ComponentName(context.applicationContext, BrickLcdComplicationService::class.java)
            ).requestUpdateAll()
        }
    }
}

/**
 * Complication Data Source powering the center screen of the BrickEmuPy Live WFF Watch Face.
 * Supplies BOTH:
 *  - Interactive crisp LCD / handheld bitmap (tap to open full live WearMainActivity)
 *  - Inverted AMOLED Always-On Display bitmap (white active pixels on transparent canvas so WFF
 *    natively tints active pixels to Pure White or any selected Pixel Watch Customize color on #000000!)
 */
class BrickLcdComplicationService : SuspendingComplicationDataSourceService() {

    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        if (type != ComplicationType.SMALL_IMAGE) return null
        val (interactiveBmp, ambientBmp) = renderPlaceholderBitmaps()
        val img = SmallImage.Builder(
            Icon.createWithBitmap(interactiveBmp),
            SmallImageType.PHOTO
        )
            .setAmbientImage(Icon.createWithBitmap(ambientBmp))
            .build()
        return SmallImageComplicationData.Builder(
            img,
            PlainComplicationText.Builder("BrickEmuPy Live Handheld").build()
        ).build()
    }

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        if (request.complicationType != ComplicationType.SMALL_IMAGE) return null
        val store = WearSyncedStore(applicationContext)
        val games = store.listGames()
        val active = games.firstOrNull { it.id == store.activeGameId } ?: games.firstOrNull()
        val prepared = active?.let { runCatching { store.prepareGame(it) }.getOrNull() }

        val size = 450
        val interactiveBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val ambientBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)

        if (prepared != null) {
            try {
                val vram = store.loadLastVram(prepared.item.id)
                val fullScreen = store.watchFaceFullScreenLcd
                val arcIcons = store.watchFaceArcIcons
                val fillCircle = store.watchFaceFillCircle
                val bounds = RectF(0f, 0f, size.toFloat(), size.toFloat())

                val ic = Canvas(interactiveBmp)
                ic.drawColor(Color.TRANSPARENT)
                prepared.svgScene.drawWatchFaceScene(
                    canvas = ic,
                    drawBounds = bounds,
                    vram = vram,
                    style = store.lcdStyle,
                    fullScreenLcd = fullScreen,
                    isAmbient = false,
                    ambientPixelColor = Color.WHITE,
                    wrapIconsInArc = arcIcons,
                    fillCircularBackground = fillCircle,
                    topInsetFrac = 0.095f,
                    bottomInsetFrac = 0.165f
                )

                // Inverted AMOLED AOD: active pixels + curved arc icons in pure opaque white on
                // transparent background so WFF's tintColor="[CONFIGURATION.aodColor.0]" recolors
                // them cleanly on #000000 AMOLED black (bottom buttons are hidden in AOD!).
                val ac = Canvas(ambientBmp)
                ac.drawColor(Color.TRANSPARENT)
                prepared.svgScene.drawWatchFaceScene(
                    canvas = ac,
                    drawBounds = bounds,
                    vram = vram,
                    style = store.lcdStyle,
                    fullScreenLcd = true,
                    isAmbient = true,
                    ambientPixelColor = Color.WHITE,
                    wrapIconsInArc = arcIcons,
                    fillCircularBackground = false,
                    topInsetFrac = 0.105f,
                    bottomInsetFrac = 0.055f
                )
            } finally {
                prepared.svgScene.recycle()
            }
        } else {
            val (phI, phA) = renderPlaceholderBitmaps()
            Canvas(interactiveBmp).drawBitmap(phI, 0f, 0f, null)
            Canvas(ambientBmp).drawBitmap(phA, 0f, 0f, null)
        }

        val launchIntent = Intent(applicationContext, WearMainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val tapPi = PendingIntent.getActivity(
            applicationContext,
            9001,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val smallImage = SmallImage.Builder(
            Icon.createWithBitmap(interactiveBmp),
            SmallImageType.PHOTO
        )
            .setAmbientImage(Icon.createWithBitmap(ambientBmp))
            .build()

        return SmallImageComplicationData.Builder(
            smallImage,
            PlainComplicationText.Builder(active?.displayName ?: "BrickEmuPy").build()
        )
            .setTapAction(tapPi)
            .build()
    }

    private fun renderPlaceholderBitmaps(): Pair<Bitmap, Bitmap> {
        val size = 450
        val iBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val aBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val ic = Canvas(iBmp)
        val ac = Canvas(aBmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = 0xFFB8C8A8.toInt()
        ic.drawCircle(size * 0.5f, size * 0.5f, size * 0.5f, p)

        p.color = 0xFF1A2618.toInt()
        p.textAlign = Paint.Align.CENTER
        p.textSize = 36f
        p.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        ic.drawText("BrickEmuPy", size * 0.5f, size * 0.48f, p)
        p.textSize = 22f
        ic.drawText("Tap to Play Live", size * 0.5f, size * 0.58f, p)

        p.color = Color.WHITE
        p.textSize = 36f
        ac.drawText("BrickEmuPy", size * 0.5f, size * 0.52f, p)
        return iBmp to aBmp
    }
}

abstract class BaseBrickButtonComplicationService(
    private val label: String,
    private val role: String,
    private val requestCode: Int
) : SuspendingComplicationDataSourceService() {

    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        if (type != ComplicationType.SHORT_TEXT) return null
        return ShortTextComplicationData.Builder(
            PlainComplicationText.Builder(label).build(),
            PlainComplicationText.Builder("Button $label").build()
        ).build()
    }

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        if (request.complicationType != ComplicationType.SHORT_TEXT) return null
        val intent = Intent(applicationContext, BrickWatchFaceActionReceiver::class.java).apply {
            action = BrickWatchFaceActionReceiver.ACTION_WATCHFACE_BUTTON
            putExtra(BrickWatchFaceActionReceiver.EXTRA_BUTTON_ROLE, role)
        }
        val pi = PendingIntent.getBroadcast(
            applicationContext,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return ShortTextComplicationData.Builder(
            PlainComplicationText.Builder(label).build(),
            PlainComplicationText.Builder("Press Button $label").build()
        )
            .setTapAction(pi)
            .build()
    }
}

class BrickButtonAComplicationService : BaseBrickButtonComplicationService("A", "A", 9101)
class BrickButtonBComplicationService : BaseBrickButtonComplicationService("B", "B", 9102)
class BrickButtonCComplicationService : BaseBrickButtonComplicationService("C", "C", 9103)

/**
 * Handles interactive A / B / C button taps directly from the Pixel Watch WFF Watch Face,
 * forwarding the button press to the paired phone and refreshing the Watch Face LCD complication.
 */
class BrickWatchFaceActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_WATCHFACE_BUTTON = "com.brickemupy.wear.ACTION_WATCHFACE_BUTTON"
        const val EXTRA_BUTTON_ROLE = "extra_button_role"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_WATCHFACE_BUTTON) return
        val role = intent.getStringExtra(EXTRA_BUTTON_ROLE) ?: return
        val pending = goAsync()
        val appCtx = context.applicationContext

        runCatching {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (appCtx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                appCtx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib?.vibrate(VibrationEffect.createOneShot(14L, 145))
            }
        }

        scope.launch {
            try {
                val store = WearSyncedStore(appCtx)
                val games = store.listGames()
                val active = games.firstOrNull { it.id == store.activeGameId } ?: games.firstOrNull()
                val prepared = active?.let { runCatching { store.prepareGame(it) }.getOrNull() }
                val buttons = prepared?.buttonIds.orEmpty()
                prepared?.svgScene?.recycle()

                val (btnA, btnB, btnC) = ControlDefaults.resolveAbcButtons(buttons)
                val targetBtn = when (role) {
                    "A" -> btnA
                    "B" -> btnB
                    "C" -> btnC
                    else -> null
                } ?: return@launch

                val capNodes = runCatching {
                    Wearable.getCapabilityClient(appCtx)
                        .getCapability("brickemupy_phone_companion", com.google.android.gms.wearable.CapabilityClient.FILTER_REACHABLE)
                        .await()
                        .nodes
                }.getOrDefault(emptySet())
                val connectedNodes = runCatching { Wearable.getNodeClient(appCtx).connectedNodes.await() }
                    .getOrDefault(emptyList())
                val phone = (connectedNodes + capNodes).sortedByDescending { it.isNearby }.firstOrNull()

                if (phone != null) {
                    val client = Wearable.getMessageClient(appCtx)
                    val modeTag = if (phone.isNearby) "BT" else "CLOUD"
                    runCatching {
                        client.sendMessage(phone.id, WearSyncListenerService.PATH_MIRROR_START, modeTag.toByteArray(Charsets.UTF_8)).await()
                    }
                    delay(140L)
                    runCatching {
                        client.sendMessage(
                            phone.id,
                            WearSyncListenerService.PATH_REMOTE_INPUT,
                            "PULSE:$targetBtn".toByteArray(Charsets.UTF_8)
                        ).await()
                    }
                    delay(480L)
                    BrickComplicationRefresher.requestLcdRefresh(appCtx)
                    delay(1500L)
                    runCatching {
                        client.sendMessage(phone.id, WearSyncListenerService.PATH_MIRROR_STOP, ByteArray(0))
                    }
                } else {
                    // Bluetooth & Cloud offline -> try direct Wi-Fi TCP mirror pulse!
                    val host = store.lastPhoneNetworkHost
                    val activeId = active?.id
                    val netClient = WatchNetworkMirrorClient(
                        context = appCtx,
                        onVram = { v ->
                            if (activeId != null) {
                                store.saveLastVram(activeId, v)
                                BrickComplicationRefresher.requestLcdRefresh(appCtx)
                            }
                        },
                        onAudio = {},
                        onAudioReset = {},
                        onBundle = {},
                        onDisconnected = {}
                    )
                    if (netClient.connectAuto(listOfNotNull(host))) {
                        netClient.sendInput("PULSE:$targetBtn")
                        delay(700L)
                        BrickComplicationRefresher.requestLcdRefresh(appCtx)
                        netClient.disconnect(notify = false)
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }
}

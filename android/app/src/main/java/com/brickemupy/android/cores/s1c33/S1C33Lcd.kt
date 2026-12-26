package com.brickemupy.android.cores.s1c33

/**
 * 128x128 RGB565 / RGB666 TFT LCD controller (ST7735/ILI9163 class),
 * faithfully ported from `tamaemu/lcd.c`.
 */
class S1C33Lcd {
    val gram = ShortArray(S1C33Consts.GRAM_H * S1C33Consts.GRAM_W)
    var cmd: Int = 0
    var argc: Int = 0
    val args = ByteArray(16)

    // Address window & write cursor
    var xs: Int = 0
    var xe: Int = S1C33Consts.GRAM_W - 1
    var ys: Int = 0
    var ye: Int = S1C33Consts.GRAM_H - 1
    var cx: Int = 0
    var cy: Int = 0

    var madctl: Int = 0
    var colmod: Int = 0
    var sleepOut: Boolean = false
    var dispOn: Boolean = false
    var inverted: Boolean = false

    val gammaPos = ByteArray(16)
    val gammaNeg = ByteArray(16)
    var gpN: Int = 0
    var gnN: Int = 0
    val pwrC0 = ByteArray(2)
    val pwrC2 = ByteArray(1)
    val vcomC5 = ByteArray(1)
    val vcomC6 = ByteArray(1)
    var c0N: Int = 0
    var c2N: Int = 0
    var c5N: Int = 0
    var c6N: Int = 0

    val pixBuf = ByteArray(3)
    var pixN: Int = 0

    var ramwrBytes: Long = 0L
    var cmdCount: Long = 0L
    var frameMarker: Long = 0L

    fun reset() {
        gram.fill(0)
        cmd = 0
        argc = 0
        args.fill(0)
        xs = 0
        xe = S1C33Consts.GRAM_W - 1
        ys = 0
        ye = S1C33Consts.GRAM_H - 1
        cx = 0
        cy = 0
        madctl = 0
        colmod = 0
        sleepOut = false
        dispOn = false
        inverted = false
        gammaPos.fill(0)
        gammaNeg.fill(0)
        gpN = 0
        gnN = 0
        pwrC0.fill(0)
        pwrC2.fill(0)
        vcomC5.fill(0)
        vcomC6.fill(0)
        c0N = 0
        c2N = 0
        c5N = 0
        c6N = 0
        pixBuf.fill(0)
        pixN = 0
        ramwrBytes = 0L
        cmdCount = 0L
        frameMarker = 0L
    }

    private fun finishCmd() {
        if (cmd == 0) return
        when (cmd) {
            0x2A -> if (argc >= 4) {
                xs = ((args[0].toInt() and 0xFF) shl 8) or (args[1].toInt() and 0xFF)
                xe = ((args[2].toInt() and 0xFF) shl 8) or (args[3].toInt() and 0xFF)
                cx = xs
            }
            0x2B -> if (argc >= 4) {
                ys = ((args[0].toInt() and 0xFF) shl 8) or (args[1].toInt() and 0xFF)
                ye = ((args[2].toInt() and 0xFF) shl 8) or (args[3].toInt() and 0xFF)
                cy = ys
            }
            0xE0 -> if (argc >= 16) {
                args.copyInto(gammaPos, 0, 0, 16)
                gpN = 16
            }
            0xE1 -> if (argc >= 16) {
                args.copyInto(gammaNeg, 0, 0, 16)
                gnN = 16
            }
            0xC0 -> if (argc >= 1) {
                pwrC0[0] = args[0]
                pwrC0[1] = if (argc >= 2) args[1] else 0
                c0N = if (argc > 2) 2 else argc
            }
            0xC2 -> if (argc >= 1) {
                pwrC2[0] = args[0]
                c2N = 1
            }
            0xC5 -> if (argc >= 1) {
                vcomC5[0] = args[0]
                c5N = 1
            }
            0xC6 -> if (argc >= 1) {
                vcomC6[0] = args[0]
                c6N = 1
            }
        }
    }

    fun writeCmd(cRaw: Int) {
        val c = cRaw and 0xFF
        finishCmd()
        cmd = c
        argc = 0
        pixN = 0
        cmdCount++
        when (c) {
            0x01 -> { // SWRESET
                madctl = 0
                sleepOut = false
                dispOn = false
                inverted = false
                xs = 0
                xe = S1C33Consts.GRAM_W - 1
                ys = 0
                ye = S1C33Consts.GRAM_H - 1
            }
            0x10 -> sleepOut = false // SLPIN
            0x11 -> sleepOut = true  // SLPOUT
            0x20 -> inverted = false // INVOFF
            0x21 -> inverted = true  // INVON
            0x28 -> dispOn = false   // DISPOFF
            0x29 -> {                // DISPON
                dispOn = true
                frameMarker++
            }
            0x2C -> {                // RAMWR
                cx = xs
                cy = ys
            }
        }
    }

    private fun putPixel(rgb565: Int) {
        val x = cx
        val y = cy
        if (x >= 0 && x < S1C33Consts.GRAM_W && y >= 0 && y < S1C33Consts.GRAM_H) {
            gram[y * S1C33Consts.GRAM_W + x] = rgb565.toShort()
        }
        cx++
        if (cx > xe) {
            cx = xs
            cy++
            if (cy > ye) cy = ys
        }
    }

    fun writeData(dRaw: Int) {
        val d = dRaw and 0xFF
        if (cmd == 0x2C) {
            argc++
            ramwrBytes++
            // COLMOD low nibble selects RGB565 (5) or RGB666 (6, default)
            val bpp = if ((colmod and 0x0F) == 0x05) 2 else 3
            pixBuf[pixN++] = d.toByte()
            if (pixN >= bpp) {
                val p = if (bpp == 2) {
                    ((pixBuf[0].toInt() and 0xFF) shl 8) or (pixBuf[1].toInt() and 0xFF)
                } else {
                    val r6 = (pixBuf[0].toInt() and 0xFF) ushr 2
                    val g6 = (pixBuf[1].toInt() and 0xFF) ushr 2
                    val b6 = (pixBuf[2].toInt() and 0xFF) ushr 2
                    ((r6 ushr 1) shl 11) or (g6 shl 5) or (b6 ushr 1)
                }
                pixN = 0
                putPixel(p)
            }
            return
        }
        if (argc < 16) args[argc] = d.toByte()
        argc++
        if (cmd == 0x36 && argc == 1) {
            madctl = d
        } else if (cmd == 0x3A && argc == 1) {
            colmod = d
        }
    }

    @Suppress("UNUSED_PARAMETER")
    fun readData(addr: Int): Int = 0

    /**
     * Renders the visible 128x128 panel into [outPixels] as ARGB8888 (`0xAARRGGBB`).
     */
    fun render(stayAwake: Boolean, outPixels: IntArray) {
        val total = S1C33Consts.PANEL_W * S1C33Consts.PANEL_H
        if (outPixels.size < total) return
        if ((!sleepOut || !dispOn) && !stayAwake) {
            val black = 0xFF000000.toInt()
            for (i in 0 until total) outPixels[i] = black
            return
        }
        val bgr = (madctl and 0x08) != 0
        val inv = inverted
        val alpha = 0xFF000000.toInt()
        val gArr = gram
        var outIdx = 0
        for (y in 0 until S1C33Consts.PANEL_H) {
            var rowIdx = y * S1C33Consts.GRAM_W
            for (x in 0 until S1C33Consts.PANEL_W) {
                var p = gArr[rowIdx++].toInt() and 0xFFFF
                if (inv) p = p.inv() and 0xFFFF
                val r5 = (p ushr 11) and 0x1F
                val g6 = (p ushr 5) and 0x3F
                val b5 = p and 0x1F
                var r = (r5 shl 3) or (r5 ushr 2)
                val g = (g6 shl 2) or (g6 ushr 4)
                var b = (b5 shl 3) or (b5 ushr 2)
                if (bgr) {
                    val t = r
                    r = b
                    b = t
                }
                outPixels[outIdx++] = alpha or (r shl 16) or (g shl 8) or b
            }
        }
    }
}

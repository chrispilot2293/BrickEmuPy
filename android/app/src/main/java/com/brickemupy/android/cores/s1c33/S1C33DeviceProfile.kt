package com.brickemupy.android.cores.s1c33

/**
 * Hardware profile & memory-map definitions for all 8 S1C33 Color Tamagotchi models,
 * ported faithfully from `tamaemu/device.c`, `tamaemu/emu.h`, and `tamaemu/tools/dlc.c`.
 */
data class S1C33DlcKind(
    val kind: Int,
    val base: Int,
    val slotSize: Int,
    val nSlots: Int,
    val label: String
)

data class S1C33DeviceProfile(
    val name: String,
    val title: String,
    val romBase: Int,
    val romSize: Int,
    val a0ramBase: Int = S1C33Consts.PS_A0RAM_BASE,
    val a0ramSize: Int = S1C33Consts.PS_A0RAM_SIZE,
    val ioBase: Int = S1C33Consts.PS_IO_BASE,
    val ioEnd: Int = S1C33Consts.PS_IO_END,
    val ioSize: Int = S1C33Consts.PS_IO_END - S1C33Consts.PS_IO_BASE,
    val ivramBase: Int = S1C33Consts.PS_IVRAM_BASE,
    val ivramSize: Int = S1C33Consts.PS_IVRAM_SIZE,
    val dstramBase: Int = S1C33Consts.PS_DSTRAM_BASE,
    val dstramSize: Int = S1C33Consts.PS_DSTRAM_SIZE,
    val lcdCmdAddr: Int = S1C33Consts.PS_LCD_CMD_ADDR,
    val lcdDataAddr: Int = S1C33Consts.PS_LCD_DATA_ADDR,
    val irBase: Int = S1C33Consts.PS_IR_BASE,
    val irModeFlag: Int = 0,
    val irCtxPtr: Int = 0,
    val hasSleepFlag: Boolean = false,
    val sleepFlag: Int = 0,
    val wakePressLost: Boolean = false,
    val nfcPn512: Boolean = false,
    val bingoOpenPc: Int = 0,
    val bingoPlayPc: Int = 0,
    val bingoDonePc0: Int = 0,
    val bingoDonePc1: Int = 0,
    val irGpio: Boolean = false,
    val irGpioTxBit: Int = 0,
    val irGpioRxBit: Int = 0,
    val irCodeLo: Int = 0,
    val irCodeHi: Int = 0,
    val flashTopBoot: Boolean = false,
    val debugStrapHigh: Boolean = false,
    val ttbrReset: Int,
    val osc3Hz: Double,
    val supportsVdp: Boolean = false,
    val dlcCatOff: Int = 0x50,
    val dlcKinds: List<S1C33DlcKind> = emptyList()
)

object S1C33Consts {
    const val PS_ROM_BASE = 0x02000000
    const val PS_ROM_SIZE = 0x00800000      // 8 MB NOR
    const val PS_A0RAM_BASE = 0x00000000
    const val PS_A0RAM_SIZE = 0x00008000    // 32 KiB
    const val PS_IVRAM_BASE = 0x00080000
    const val PS_IVRAM_SIZE = 0x00003000    // 12 KiB
    const val PS_DSTRAM_BASE = 0x00084000
    const val PS_DSTRAM_SIZE = 0x00001000   // 4 KiB
    const val PS_IO_BASE = 0x00300000
    const val PS_IO_END = 0x00302000
    const val PS_LCD_CMD_ADDR = 0x00600000
    const val PS_LCD_DATA_ADDR = 0x00600001
    const val PS_IR_BASE = 0x00300B10
    const val PS_OSC3_HZ = 18_432_000.0

    const val IR_CTX_STATE = 0x4E4

    const val A0RAM_MAX = 0x00008000
    const val IVRAM_MAX = 0x00003000
    const val DSTRAM_MAX = 0x00001000
    const val IORAM_MAX = 0x00002000

    const val GRAM_W = 132
    const val GRAM_H = 162
    const val PANEL_W = 128
    const val PANEL_H = 128

    const val TONE_EV_N = 1024
    const val PN512_FIFO_N = 64
    const val PN512_TXQ_N = 64
    const val PN512_AIR_N = 272
    const val NFCPEER_MAX = 65536
    const val LINK_FIFO_N = 8192
    const val LINK_PEERS_MAX = 4
    const val LINK_NFC_Q = 8
}

object S1C33Devices {

    private val PS_DLC_KINDS = listOf(
        S1C33DlcKind(0, 0x5A0000, 0x0800, 20, "Meals"),
        S1C33DlcKind(1, 0x5B0000, 0x0800, 15, "Snacks"),
        S1C33DlcKind(2, 0x610000, 0x4000, 5, "Clothing"),
        S1C33DlcKind(3, 0x660000, 0x2000, 10, "Accessories"),
        S1C33DlcKind(4, 0x6B0000, 0x2000, 10, "Items"),
        S1C33DlcKind(6, 0x6F0000, 0x2000, 10, "Wallpapers"),
        S1C33DlcKind(7, 0x710000, 0x8000, 2, "Games"),
        S1C33DlcKind(8, 0x720000, 0x8000, 2, "VDP destinations"),
        S1C33DlcKind(10, 0x750000, 0x8000, 4, "VDP recipes")
    )

    private val IDL_DLC_KINDS = listOf(
        S1C33DlcKind(0, 0x590000, 0x0800, 20, "Meals"),
        S1C33DlcKind(1, 0x5A0000, 0x0800, 20, "Snacks"),
        S1C33DlcKind(2, 0x600000, 0x4000, 5, "Clothing"),
        S1C33DlcKind(3, 0x650000, 0x2000, 10, "Accessories"),
        S1C33DlcKind(4, 0x6A0000, 0x2000, 10, "Items"),
        S1C33DlcKind(5, 0x740000, 0x8000, 5, "Daily Items"),
        S1C33DlcKind(6, 0x780000, 0x2000, 10, "Wallpapers"),
        S1C33DlcKind(7, 0x7A0000, 0x8000, 2, "Games"),
        S1C33DlcKind(8, 0x7B0000, 0x8000, 2, "Destinations")
    )

    private val ID_DLC_KINDS = listOf(
        S1C33DlcKind(0, 0x3C0000, 0x0800, 6, "Meals"),
        S1C33DlcKind(1, 0x3C3800, 0x0800, 3, "Snacks"),
        S1C33DlcKind(2, 0x370000, 0x1800, 4, "Toys"),
        S1C33DlcKind(3, 0x3A0000, 0x0800, 10, "Letters"),
        S1C33DlcKind(4, 0x390000, 0x2000, 4, "Interior"),
        S1C33DlcKind(5, 0x360000, 0x8000, 2, "Games"),
        S1C33DlcKind(6, 0x380000, 0x2000, 5, "Outfits"),
        S1C33DlcKind(7, 0x38E000, 0x2000, 1, "Backdrop"),
        S1C33DlcKind(8, 0x3B0000, 0x2000, 3, "Accessories"),
        S1C33DlcKind(9, 0x0E0000, 0x8000, 1, "Outings")
    )

    private val FOURU_DLC_KINDS = listOf(
        S1C33DlcKind(15, 0x5A0000, 0x2000, 4, "Decorations"),
        S1C33DlcKind(0, 0x5B0000, 0x0800, 20, "Meals"),
        S1C33DlcKind(1, 0x5C0000, 0x0800, 20, "Snacks"),
        S1C33DlcKind(2, 0x610000, 0x4000, 5, "Clothes"),
        S1C33DlcKind(3, 0x660000, 0x2000, 10, "Accessories"),
        S1C33DlcKind(4, 0x6C0000, 0x2000, 15, "TamaDepa"),
        S1C33DlcKind(6, 0x6F0000, 0x2000, 10, "Gotchi Interior"),
        S1C33DlcKind(7, 0x710000, 0x8000, 2, "Game Center"),
        S1C33DlcKind(8, 0x720000, 0x8000, 4, "Door Icon"),
        S1C33DlcKind(16, 0x740000, 0x2000, 1, "Coupon"),
        S1C33DlcKind(17, 0x750000, 0x8000, 1, "Bingo"),
        S1C33DlcKind(18, 0x760000, 0x8000, 1, "Gashapon"),
        S1C33DlcKind(19, 0x780000, 0x8000, 8, "Characters")
    )

    val PS = S1C33DeviceProfile(
        name = "ps",
        title = "Tamagotchi P's",
        romBase = S1C33Consts.PS_ROM_BASE,
        romSize = S1C33Consts.PS_ROM_SIZE,
        irModeFlag = 0x00000DB3,
        hasSleepFlag = true,
        sleepFlag = 0x0000146C,
        ttbrReset = 0x02400000,
        osc3Hz = S1C33Consts.PS_OSC3_HZ,
        supportsVdp = true,
        dlcKinds = PS_DLC_KINDS
    )

    val IDL = S1C33DeviceProfile(
        name = "idl",
        title = "Tamagotchi iD L",
        romBase = S1C33Consts.PS_ROM_BASE,
        romSize = S1C33Consts.PS_ROM_SIZE,
        irCtxPtr = 0x00084350,
        hasSleepFlag = true,
        sleepFlag = 0x00000FD8,
        ttbrReset = 0x02400000,
        osc3Hz = S1C33Consts.PS_OSC3_HZ,
        dlcKinds = IDL_DLC_KINDS
    )

    val ID = S1C33DeviceProfile(
        name = "id",
        title = "Tamagotchi iD",
        romBase = 0x00C00000,
        romSize = 0x00400000,
        irCtxPtr = 0x000842BC,
        hasSleepFlag = true,
        sleepFlag = 0x00000EFC,
        ttbrReset = 0x00C00000,
        osc3Hz = S1C33Consts.PS_OSC3_HZ,
        dlcCatOff = 0x4F,
        dlcKinds = ID_DLC_KINDS
    )

    val ID_MELODY = S1C33DeviceProfile(
        name = "id-melody",
        title = "Tamagotchi iD Melody",
        romBase = 0x00C00000,
        romSize = 0x00400000,
        irCtxPtr = 0x000842B8,
        hasSleepFlag = true,
        sleepFlag = 0x000011E0,
        ttbrReset = 0x00C00000,
        osc3Hz = S1C33Consts.PS_OSC3_HZ,
        dlcCatOff = 0x4F,
        dlcKinds = ID_DLC_KINDS
    )

    val FOUR_U_PLUS = S1C33DeviceProfile(
        name = "4u",
        title = "Tamagotchi 4U+",
        romBase = S1C33Consts.PS_ROM_BASE,
        romSize = S1C33Consts.PS_ROM_SIZE,
        nfcPn512 = true,
        bingoOpenPc = 0x02514704,
        bingoPlayPc = 0x02510CF0,
        bingoDonePc0 = 0x02510CDA,
        bingoDonePc1 = 0x02510DB4,
        hasSleepFlag = true,
        sleepFlag = 0x00001440,
        wakePressLost = true,
        ttbrReset = 0x02400000,
        osc3Hz = 30_000_000.0,
        dlcKinds = FOURU_DLC_KINDS
    )

    val FOUR_U_PLAIN = S1C33DeviceProfile(
        name = "4u-plain",
        title = "Tamagotchi 4U",
        romBase = S1C33Consts.PS_ROM_BASE,
        romSize = S1C33Consts.PS_ROM_SIZE,
        nfcPn512 = true,
        bingoOpenPc = 0x024E9C5A,
        bingoPlayPc = 0x024E624C,
        bingoDonePc0 = 0x024E6236,
        bingoDonePc1 = 0x024E6310,
        hasSleepFlag = true,
        sleepFlag = 0x00001534,
        wakePressLost = true,
        ttbrReset = 0x02400000,
        osc3Hz = 30_000_000.0,
        dlcKinds = FOURU_DLC_KINDS
    )

    val PLUS_COLOR = S1C33DeviceProfile(
        name = "plus-color",
        title = "Tamagotchi Plus Color",
        romBase = 0x00C00000,
        romSize = 0x00400000,
        irGpio = true,
        irGpioTxBit = 3,
        irGpioRxBit = 5,
        irCodeLo = 0x00C31000,
        irCodeHi = 0x00C32400,
        flashTopBoot = true,
        debugStrapHigh = true,
        hasSleepFlag = true,
        sleepFlag = 0x00000368,
        ttbrReset = 0x00C00000,
        osc3Hz = 20_000_000.0
    )

    val PLUS_COLOR_HEXA = S1C33DeviceProfile(
        name = "plus-color-hexa",
        title = "Tamagotchi Plus Color (Hexagontchi)",
        romBase = 0x00C00000,
        romSize = 0x00400000,
        irGpio = true,
        irGpioTxBit = 3,
        irGpioRxBit = 5,
        irCodeLo = 0x00C44300,
        irCodeHi = 0x00C45700,
        flashTopBoot = true,
        debugStrapHigh = false,
        hasSleepFlag = true,
        sleepFlag = 0x00000000,
        ttbrReset = 0x00C00000,
        osc3Hz = 20_000_000.0
    )

    val ALL: List<S1C33DeviceProfile> = listOf(
        PS, IDL, ID, ID_MELODY, FOUR_U_PLUS, FOUR_U_PLAIN, PLUS_COLOR, PLUS_COLOR_HEXA
    )

    /**
     * Resolves canonical tamaemu names (`ps`, `idl`, `id`, `id-melody`, `4u`, `4u-plain`,
     * `plus-color`, `plus-color-hexa`) as well as underscore/friendly aliases (`plus_color`,
     * `hexagontchi`, `id_melody`, `4u_plus`, `4u+`, etc.).
     */
    fun find(deviceKey: String?): S1C33DeviceProfile? {
        if (deviceKey.isNullOrBlank()) return null
        return when (deviceKey.trim().lowercase()) {
            "ps", "p's", "tamagotchi_ps", "tamagotchips" -> PS
            "idl", "id_l", "id-l", "tamagotchi_idl" -> IDL
            "id", "tamagotchi_id" -> ID
            "id-melody", "id_melody", "idmelody", "lovelymelody" -> ID_MELODY
            "4u", "4u_plus", "4u-plus", "4u+", "4uplus" -> FOUR_U_PLUS
            "4u-plain", "4u_plain", "4uplain" -> FOUR_U_PLAIN
            "plus-color", "plus_color", "pluscolor", "tmgc+c" -> PLUS_COLOR
            "plus-color-hexa", "plus_color_hexa", "hexagontchi", "hexa" -> PLUS_COLOR_HEXA
            else -> null
        }
    }
}

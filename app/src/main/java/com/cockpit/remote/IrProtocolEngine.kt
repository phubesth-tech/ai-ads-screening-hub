package com.cockpit.remote

import android.hardware.ConsumerIrManager
import android.util.Base64

class IrProtocolEngine(private val ir: ConsumerIrManager?) {

    fun hasEmitter(): Boolean = ir?.hasIrEmitter() == true

    fun getFrequencies(): String {
        val ranges = ir?.carrierFrequencies ?: return "NONE"
        return ranges.joinToString(", ") { "${it.minFrequency}-${it.maxFrequency}Hz" }
    }

    private fun sendPattern(freqHz: Int, pattern: IntArray, label: String): String {
        val manager = ir ?: return "ERR:NO_IR_SERVICE"
        if (!manager.hasIrEmitter()) return "ERR:NO_IR_HARDWARE"
        if (pattern.isEmpty()) return "ERR:EMPTY_PATTERN"
        return try {
            val safePattern = IntArray(pattern.size) { i -> pattern[i].coerceAtLeast(10) }
            manager.transmit(freqHz, safePattern)
            "OK:$label (${freqHz}Hz, ${safePattern.size}p)"
        } catch (e: Exception) {
            "ERR:${e.message}"
        }
    }

    fun transmitRaw(freqHz: Int, rawData: String): String {
        val tokens = rawData.trim().split(Regex("[,\\s]+")).filter { it.isNotEmpty() }
        val pattern = try {
            tokens.map { it.toInt() }.toIntArray()
        } catch (e: Exception) {
            return "ERR:INVALID_RAW_NUMBER"
        }
        return sendPattern(freqHz, pattern, "RAW")
    }

    fun transmitProntoHex(prontoHex: String): String {
        val words = try {
            prontoHex.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16) }
        } catch (e: Exception) {
            return "ERR:INVALID_PRONTO_HEX"
        }
        if (words.size < 6 || words[0] != 0) return "ERR:UNSUPPORTED_PRONTO"
        val freqHz = (1_000_000.0 / (words[1] * 0.241246)).toInt()
        val periodUs = 1_000_000.0 / freqHz
        val pattern = words.drop(4).map { (it * periodUs).toInt().coerceAtLeast(50) }.toIntArray()
        return sendPattern(freqHz, pattern, "PRONTO")
    }

    fun transmitBroadlinkBase64(b64: String): String {
        return try {
            val raw = Base64.decode(b64.trim(), Base64.DEFAULT)
            if (raw.size < 6 || (raw[0].toInt() and 0xFF) != 0x26) {
                return "ERR:NOT_BROADLINK_IR"
            }
            val length = (raw[2].toInt() and 0xFF) or ((raw[3].toInt() and 0xFF) shl 8)
            val pulses = ArrayList<Int>(length)
            var i = 4
            val end = (4 + length).coerceAtMost(raw.size)
            while (i < end) {
                var v = raw[i].toInt() and 0xFF
                i++
                if (v == 0) {
                    if (i + 1 >= end) break
                    v = ((raw[i].toInt() and 0xFF) shl 8) or (raw[i + 1].toInt() and 0xFF)
                    i += 2
                }
                val us = ((v * 1_000_000.0) / 32768.0).toInt().coerceAtLeast(50)
                pulses.add(us)
            }
            if (pulses.size % 2 == 0 && pulses.isNotEmpty()) pulses.removeAt(pulses.lastIndex)
            sendPattern(38000, pulses.toIntArray(), "SMARTIR_BL")
        } catch (e: Exception) {
            "ERR:BL_${e.message}"
        }
    }

    fun transmit32BitMsb(protocol: String, hexCode: String): String {
        val code = try {
            hexCode.removePrefix("0x").removePrefix("0X").trim().toLong(16)
        } catch (e: Exception) {
            return "ERR:BAD_HEX"
        }
        val isSamsung = protocol.equals("SAMSUNG32", ignoreCase = true)
        val headerMark = if (isSamsung) 4500 else 9000
        val headerSpace = 4500
        val pulses = ArrayList<Int>(68)
        pulses.add(headerMark)
        pulses.add(headerSpace)
        for (bit in 31 downTo 0) {
            pulses.add(560)
            pulses.add(if (((code shr bit) and 1L) == 1L) 1690 else 560)
        }
        pulses.add(560)
        return sendPattern(38000, pulses.toIntArray(), "${protocol.uppercase()}(0x${hexCode.uppercase()})")
    }

    fun transmitFlipperParsed(protocol: String, addressHex: String, commandHex: String): String {
        val addrBytes = parseFlipperBytes(addressHex)
        val cmdBytes = parseFlipperBytes(commandHex)
        if (addrBytes.isEmpty() || cmdBytes.isEmpty()) return "ERR:BAD_FLIPPER_BYTES"

        return when (protocol.trim().uppercase()) {
            "NEC" -> {
                val a0 = addrBytes[0]
                val c0 = cmdBytes[0]
                sendLsbPulseDistance(38000, 9000, 4500, 560, 560, 1690, intArrayOf(a0, a0.inv() and 0xFF, c0, c0.inv() and 0xFF), "NEC")
            }
            "NECEXT", "NEC42", "NEC42EXT" -> {
                val a0 = addrBytes[0]
                val a1 = if (addrBytes.size > 1) addrBytes[1] else 0
                val c0 = cmdBytes[0]
                val c1 = if (cmdBytes.size > 1) cmdBytes[1] else 0
                sendLsbPulseDistance(38000, 9000, 4500, 560, 560, 1690, intArrayOf(a0, a1, c0, c1), protocol)
            }
            "SAMSUNG32" -> {
                val a0 = addrBytes[0]
                val c0 = cmdBytes[0]
                sendLsbPulseDistance(38000, 4500, 4500, 560, 560, 1690, intArrayOf(a0, a0, c0, c0.inv() and 0xFF), "Samsung32")
            }
            "SIRC", "SIRC12" -> sendSonySirc(addrBytes[0], cmdBytes[0], 12)
            "SIRC15" -> sendSonySirc(addrBytes[0], cmdBytes[0], 15)
            "SIRC20" -> {
                val extAddr = addrBytes[0] or ((if (addrBytes.size > 1) addrBytes[1] else 0) shl 8)
                sendSonySirc(extAddr, cmdBytes[0], 20)
            }
            "KASEIKYO" -> {
                val b0 = if (addrBytes.size > 0) addrBytes[0] else 0x02
                val b1 = if (addrBytes.size > 1) addrBytes[1] else 0x20
                val b2 = if (addrBytes.size > 2) addrBytes[2] else 0x80
                val b3 = if (addrBytes.size > 3) addrBytes[3] else 0x00
                val b4 = cmdBytes[0]
                val b5 = (b2 xor b3 xor b4) and 0xFF
                sendLsbPulseDistance(37000, 3500, 1750, 435, 435, 1300, intArrayOf(b0, b1, b2, b3, b4, b5), "Kaseikyo")
            }
            "RC5", "RC5X" -> sendRc5(addrBytes[0], cmdBytes[0])
            "RC6" -> sendRc6(addrBytes[0], cmdBytes[0])
            else -> {
                val a0 = addrBytes[0]
                val a1 = if (addrBytes.size > 1) addrBytes[1] else (a0.inv() and 0xFF)
                val c0 = cmdBytes[0]
                val c1 = if (cmdBytes.size > 1) cmdBytes[1] else (c0.inv() and 0xFF)
                sendLsbPulseDistance(38000, 9000, 4500, 560, 560, 1690, intArrayOf(a0, a1, c0, c1), "AUTO:$protocol")
            }
        }
    }

    fun sendSonySirc(address: Int, command: Int, bits: Int): String {
        val pulses = ArrayList<Int>(150)
        val addrBits = bits - 7
        repeat(3) { rep ->
            pulses.add(2400); pulses.add(600)
            var frameUs = 3000
            for (i in 0 until 7) {
                val mark = if (((command shr i) and 1) == 1) 1200 else 600
                pulses.add(mark); pulses.add(600); frameUs += mark + 600
            }
            for (i in 0 until addrBits) {
                val mark = if (((address shr i) and 1) == 1) 1200 else 600
                pulses.add(mark); pulses.add(600); frameUs += mark + 600
            }
            if (rep < 2) pulses[pulses.lastIndex] = (45000 - frameUs + 600).coerceAtLeast(10000)
        }
        return sendPattern(40000, pulses.toIntArray(), "SONY_SIRC$bits")
    }

    private fun sendRc5(address: Int, command: Int): String {
        val unit = 889
        val fieldBit = if (command >= 64) 0 else 1
        val frame = (1 shl 13) or (fieldBit shl 12) or ((address and 0x1F) shl 6) or (command and 0x3F)
        val rawLevels = ArrayList<Pair<Boolean, Int>>()
        for (bit in 13 downTo 0) {
            if (((frame shr bit) and 1) == 1) {
                rawLevels.add(false to unit); rawLevels.add(true to unit)
            } else {
                rawLevels.add(true to unit); rawLevels.add(false to unit)
            }
        }
        return sendPattern(36000, mergeLevelsToPulses(rawLevels), "RC5")
    }

    private fun sendRc6(address: Int, command: Int): String {
        val unit = 444
        val rawLevels = ArrayList<Pair<Boolean, Int>>()
        rawLevels.add(true to unit * 6); rawLevels.add(false to unit * 2)
        fun addBit(v: Int, w: Int = unit) {
            if (v == 1) { rawLevels.add(true to w); rawLevels.add(false to w) }
            else { rawLevels.add(false to w); rawLevels.add(true to w) }
        }
        addBit(1); addBit(0); addBit(0); addBit(0); addBit(0, unit * 2)
        val payload = ((address and 0xFF) shl 8) or (command and 0xFF)
        for (bit in 15 downTo 0) addBit((payload shr bit) and 1)
        return sendPattern(36000, mergeLevelsToPulses(rawLevels), "RC6")
    }

    private fun mergeLevelsToPulses(levels: List<Pair<Boolean, Int>>): IntArray {
        val result = ArrayList<Int>()
        var started = false
        var lastState = true
        for ((isMark, dur) in levels) {
            if (!started) {
                if (!isMark) continue
                started = true; lastState = true; result.add(dur)
            } else if (isMark == lastState) {
                result[result.lastIndex] = result.last() + dur
            } else {
                lastState = isMark; result.add(dur)
            }
        }
        if (result.size % 2 == 0 && result.isNotEmpty()) result.add(100)
        return result.toIntArray()
    }

    private fun sendLsbPulseDistance(
        freqHz: Int, hdrMark: Int, hdrSpace: Int, bitMark: Int,
        zeroSpace: Int, oneSpace: Int, bytes: IntArray, label: String
    ): String {
        val pulses = ArrayList<Int>(bytes.size * 16 + 4)
        pulses.add(hdrMark); pulses.add(hdrSpace)
        for (b in bytes) {
            for (bit in 0 until 8) {
                pulses.add(bitMark)
                pulses.add(if (((b shr bit) and 1) == 1) oneSpace else zeroSpace)
            }
        }
        pulses.add(bitMark)
        return sendPattern(freqHz, pulses.toIntArray(), label)
    }

    private fun parseFlipperBytes(hexStr: String): IntArray {
        return hexStr.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            .mapNotNull { it.toIntOrNull(16) }.toIntArray()
    }

    fun sendAcState(brand: String, power: Boolean, tempC: Int, mode: String, fan: Int, swing: Boolean): String {
        val t = tempC.coerceIn(16, 30)
        return when (brand.lowercase()) {
            "aux" -> sendAuxAc(power, t, mode, fan, swing)
            "samsung21", "samsung" -> sendSamsungAc(power, t, mode, fan, swing, true)
            "samsung14" -> sendSamsungAc(power, t, mode, fan, swing, false)
            "lg" -> sendLgAc(power, t, mode, fan, swing)
            "midea", "carrier", "toshiba", "saijo" -> sendCoolixAc(power, t, mode, fan, swing)
            "gree", "haier", "tcl" -> sendGreeAc(power, t, mode, fan, swing)
            "mitsubishi" -> sendMitsubishiAc(power, t, mode, fan, swing)
            "daikin" -> sendDaikinAc(power, t, mode, fan, swing)
            "panasonic" -> sendPanasonicAc(power, t, mode, fan, swing)
            "sharp" -> sendSharpAc(power, t, mode, fan, swing)
            else -> sendCoolixAc(power, t, mode, fan, swing)
        }
    }

    private fun sendAuxAc(power: Boolean, temp: Int, mode: String, fan: Int, swing: Boolean): String {
        val f = IntArray(13)
        f[0] = 0xC3
        val vSwing = if (swing) 0x00 else 0x07
        f[1] = (((temp - 8).coerceIn(8, 24)) shl 3) or vSwing
        f[2] = 0xE0
        f[3] = 0x00
        val fanBits = when (fan) {
            0 -> 0x05 // AUTO
            1 -> 0x03 // LOW
            2 -> 0x02 // MED
            3 -> 0x01 // HIGH
            else -> 0x01 // TURBO/HIGH
        }
        f[4] = (fanBits shl 5)
        f[5] = 0x00
        val modeBits = when (mode.uppercase()) {
            "AUTO" -> 0x00
            "COOL" -> 0x01
            "DRY" -> 0x02
            "FAN" -> 0x06
            else -> 0x01
        }
        f[6] = (modeBits shl 5)
        f[7] = 0x00
        f[8] = 0x00
        f[9] = if (power) 0x20 else 0x00
        f[10] = 0x00
        f[11] = 0x00
        var sum = 0
        for (i in 0..11) sum += f[i]
        f[12] = sum and 0xFF
        return sendLsbPulseDistance(38000, 9000, 4500, 560, 560, 1690, f, "AUX_AC(${if (power) "${temp}C" else "OFF"})")
    }

    private fun sendSamsungAc(power: Boolean, temp: Int, mode: String, fan: Int, swing: Boolean, extended21: Boolean): String {
        val p1 = intArrayOf(0x02, 0x92, 0x0F, 0x00, 0x00, 0x00, 0xF0)
        val pMid = intArrayOf(0x01, 0x02, 0xFE, 0x71, 0x00, 0x15, 0xF0)
        val pLast = intArrayOf(0x01, 0xD2, 0x0F, 0x00, 0x00, 0x00, 0x00)

        if (!power) {
            p1[1] = 0xB2; p1[5] = 0x00; p1[6] = 0xC0
            pLast[1] = 0x02; pLast[5] = 0x00; pLast[6] = 0xC0
        } else {
            pLast[2] = if (swing) 0xAE else 0xFE
            pLast[4] = ((temp - 16) shl 4) and 0xF0
            val modeCode = when (mode.uppercase()) {
                "AUTO" -> 0x00; "COOL" -> 0x01; "DRY" -> 0x02; "FAN" -> 0x03; else -> 0x01
            }
            val fanCode = when (fan) {
                0 -> 0x00; 1 -> 0x02; 2 -> 0x04; 3 -> 0x05; else -> 0x05
            }
            pLast[5] = ((modeCode and 0x07) shl 4) or ((fanCode and 0x07) shl 1)
            pLast[6] = 0xF0
            var ones = 0
            for (i in pLast.indices) if (i != 1) ones += Integer.bitCount(pLast[i] and 0xFF)
            val chk = (15 - (ones % 16)) and 0x0F
            pLast[1] = (chk shl 4) or 0x02
        }

        val pulses = ArrayList<Int>(420)
        // Wake-up header required by Samsung AC receivers
        pulses.add(690)
        pulses.add(17844)
        fun appendSection(bytes: IntArray) {
            pulses.add(3000); pulses.add(9000)
            for (b in bytes) {
                for (bit in 0 until 8) {
                    pulses.add(550)
                    pulses.add(if (((b shr bit) and 1) == 1) 1500 else 500)
                }
            }
            pulses.add(550)
        }
        appendSection(p1)
        pulses.add(3000)
        if (extended21) {
            appendSection(pMid)
            pulses.add(3000)
        }
        appendSection(pLast)
        val tag = if (extended21) "SAMSUNG21_AC" else "SAMSUNG14_AC"
        return sendPattern(38000, pulses.toIntArray(), "$tag(${if (power) "${temp}C" else "OFF"})")
    }

    private fun sendLgAc(power: Boolean, temp: Int, mode: String, fan: Int, swing: Boolean): String {
        val code: Long = if (!power) 0x88C0051L else {
            val modeNib = when (mode.uppercase()) {
                "COOL" -> 0x0; "DRY" -> 0x1; "FAN" -> 0x2; "AUTO" -> 0x3; else -> 0x0
            }
            val tempNib = (temp - 15).coerceIn(1, 15)
            val fanNib = when (fan) { 0 -> 0x5; 1 -> 0x0; 2 -> 0x2; 3 -> 0x4; else -> 0x4 }
            val raw24 = (0x880 shl 12) or (modeNib shl 8) or (tempNib shl 4) or fanNib
            var sum = 0
            for (shift in 0..20 step 4) sum += (raw24 shr shift) and 0xF
            ((raw24.toLong() shl 4) or (sum and 0xF).toLong())
        }
        val pulses = ArrayList<Int>(64)
        pulses.add(3260); pulses.add(9850)
        for (bit in 27 downTo 0) {
            pulses.add(530)
            pulses.add(if (((code shr bit) and 1L) == 1L) 1580 else 530)
        }
        pulses.add(530)
        return sendPattern(38000, pulses.toIntArray(), "LG_AC(${if (power) "${temp}C" else "OFF"})")
    }

    private fun sendCoolixAc(power: Boolean, temp: Int, mode: String, fan: Int, swing: Boolean): String {
        val tempMap = intArrayOf(0x0, 0x0, 0x1, 0x3, 0x2, 0x6, 0x7, 0x5, 0x4, 0xC, 0xD, 0x9, 0x8, 0xA, 0xB)
        val b0 = 0xB2
        val b1: Int; val b2: Int
        if (!power) { b1 = 0x7B; b2 = 0xE0 } else {
            val fanBits = when (fan) { 0 -> 0xB; 1 -> 0x9; 2 -> 0x5; 3 -> 0x3; else -> 0x3 }
            val modeBits = when (mode.uppercase()) { "COOL" -> 0x0; "DRY" -> 0x4; "AUTO" -> 0x8; "FAN" -> 0x4; else -> 0x0 }
            b1 = (fanBits shl 4) or 0x0F
            b2 = (tempMap[(temp - 16).coerceIn(0, 14)] shl 4) or modeBits
        }
        val bytes = intArrayOf(b0, b0.inv() and 0xFF, b1, b1.inv() and 0xFF, b2, b2.inv() and 0xFF)
        val pulses = ArrayList<Int>(210)
        repeat(2) { rep ->
            pulses.add(4700); pulses.add(4400)
            for (b in bytes) {
                for (bit in 7 downTo 0) {
                    pulses.add(560); pulses.add(if (((b shr bit) and 1) == 1) 1680 else 560)
                }
            }
            pulses.add(560)
            if (rep == 0) pulses.add(5200)
        }
        return sendPattern(38000, pulses.toIntArray(), "MIDEA_COOLIX(${if (power) "${temp}C" else "OFF"})")
    }

    private fun sendGreeAc(power: Boolean, temp: Int, mode: String, fan: Int, swing: Boolean): String {
        val modeBits = when (mode.uppercase()) { "AUTO" -> 0; "COOL" -> 1; "DRY" -> 2; "FAN" -> 3; else -> 1 }
        val b0 = (modeBits and 0x07) or (if (power) 0x08 else 0x00) or ((fan.coerceIn(0, 3) and 0x03) shl 4) or (if (swing) 0x40 else 0x00)
        val b1 = (temp - 16).coerceIn(0, 14)
        val b2 = 0x20; val b3 = 0x50; val b4 = if (swing) 0x01 else 0x00
        val chk = (((b0 and 0x0F) + (b1 and 0x0F) + (b2 and 0x0F) + (b3 and 0x0F) + ((b4 shr 4) and 0x0F) + 10) and 0x0F)
        val b7 = (chk shl 4)
        val pulses = ArrayList<Int>(150)
        pulses.add(9000); pulses.add(4500)
        fun appendLsb(b: Int, count: Int = 8) {
            for (bit in 0 until count) {
                pulses.add(620); pulses.add(if (((b shr bit) and 1) == 1) 1660 else 540)
            }
        }
        appendLsb(b0); appendLsb(b1); appendLsb(b2); appendLsb(b3); appendLsb(0b010, 3)
        pulses.add(620); pulses.add(20000)
        appendLsb(b4); appendLsb(0); appendLsb(0); appendLsb(b7); pulses.add(620)
        return sendPattern(38000, pulses.toIntArray(), "GREE_AC(${if (power) "${temp}C" else "OFF"})")
    }

    private fun sendMitsubishiAc(power: Boolean, temp: Int, mode: String, fan: Int, swing: Boolean): String {
        val frame = IntArray(18)
        frame[0] = 0x23; frame[1] = 0xCB; frame[2] = 0x26; frame[3] = 0x01; frame[4] = 0x00
        frame[5] = if (power) 0x20 else 0x00
        frame[6] = when (mode.uppercase()) { "COOL" -> 0x18; "DRY" -> 0x10; "AUTO" -> 0x20; "FAN" -> 0x38; else -> 0x18 }
        frame[7] = (temp - 16).coerceIn(0, 15); frame[8] = 0x30
        frame[9] = fan.coerceIn(0, 4) or (if (swing) 0x38 else 0x08)
        var sum = 0; for (i in 0..16) sum += frame[i]; frame[17] = sum and 0xFF
        val pulses = ArrayList<Int>(600)
        repeat(2) { rep ->
            pulses.add(3400); pulses.add(1750)
            for (b in frame) for (bit in 0 until 8) {
                pulses.add(450); pulses.add(if (((b shr bit) and 1) == 1) 1300 else 420)
            }
            pulses.add(450); if (rep == 0) pulses.add(17100)
        }
        return sendPattern(38000, pulses.toIntArray(), "MITSUBISHI_AC(${if (power) "${temp}C" else "OFF"})")
    }

    private fun sendDaikinAc(power: Boolean, temp: Int, mode: String, fan: Int, swing: Boolean): String {
        val f1 = intArrayOf(0x11, 0xDA, 0x27, 0x00, 0xC5, 0x00, 0x00, 0xD7)
        val f2 = intArrayOf(0x11, 0xDA, 0x27, 0x00, 0x42, 0x00, 0x00, 0x54)
        val f3 = IntArray(19)
        f3[0] = 0x11; f3[1] = 0xDA; f3[2] = 0x27
        val modeCode = when (mode.uppercase()) { "AUTO" -> 0x00; "DRY" -> 0x20; "COOL" -> 0x30; "FAN" -> 0x60; else -> 0x30 }
        f3[5] = modeCode or 0x08 or (if (power) 0x01 else 0x00)
        f3[6] = (temp * 2) and 0xFF
        val fanCode = when (fan) { 0 -> 0xA0; 1 -> 0x30; 2 -> 0x50; 3 -> 0x70; else -> 0x70 }
        f3[8] = fanCode or (if (swing) 0x0F else 0x00)
        f3[16] = 0xC0
        var sum = 0; for (i in 0..17) sum += f3[i]; f3[18] = sum and 0xFF
        val pulses = ArrayList<Int>(600)
        fun appendFrame(bytes: IntArray) {
            pulses.add(3650); pulses.add(1620)
            for (b in bytes) for (bit in 0 until 8) {
                pulses.add(430); pulses.add(if (((b shr bit) and 1) == 1) 1280 else 430)
            }
            pulses.add(430)
        }
        appendFrame(f1); pulses.add(29000); appendFrame(f2); pulses.add(29000); appendFrame(f3)
        return sendPattern(38000, pulses.toIntArray(), "DAIKIN_AC(${if (power) "${temp}C" else "OFF"})")
    }

    private fun sendPanasonicAc(power: Boolean, temp: Int, mode: String, fan: Int, swing: Boolean): String {
        val f1 = intArrayOf(0x02, 0x20, 0xE0, 0x04, 0x00, 0x00, 0x00, 0x06)
        val f2 = IntArray(19)
        f2[0] = 0x02; f2[1] = 0x20; f2[2] = 0xE0; f2[3] = 0x04
        val modeNib = when (mode.uppercase()) { "AUTO" -> 0x00; "DRY" -> 0x20; "COOL" -> 0x30; "FAN" -> 0x60; else -> 0x30 }
        f2[5] = modeNib or 0x08 or (if (power) 0x01 else 0x00)
        f2[6] = (temp * 2) and 0xFF; f2[7] = 0x80
        val fanNib = when (fan) { 0 -> 0xA0; 1 -> 0x30; 2 -> 0x50; 3 -> 0x70; else -> 0x70 }
        f2[8] = fanNib or (if (swing) 0x0F else 0x02)
        f2[13] = 0x10; f2[15] = 0x80; f2[17] = 0x06
        var sum = 0; for (i in 0..17) sum += f2[i]; f2[18] = sum and 0xFF
        val pulses = ArrayList<Int>(480)
        fun appendPana(bytes: IntArray) {
            pulses.add(3500); pulses.add(1750)
            for (b in bytes) for (bit in 0 until 8) {
                pulses.add(435); pulses.add(if (((b shr bit) and 1) == 1) 1300 else 435)
            }
            pulses.add(435)
        }
        appendPana(f1); pulses.add(10000); appendPana(f2)
        return sendPattern(37000, pulses.toIntArray(), "PANASONIC_AC(${if (power) "${temp}C" else "OFF"})")
    }

    private fun sendSharpAc(power: Boolean, temp: Int, mode: String, fan: Int, swing: Boolean): String {
        val f = intArrayOf(0xAA, 0x5A, 0xCF, 0x10, 0x00, 0x00, 0x00, 0x06, 0x08, 0x80, 0x04, 0xF0, 0x01)
        f[4] = (temp - 15).coerceIn(1, 15) or 0xC0
        f[5] = if (power) 0x11 else 0x21
        val modeCode = when (mode.uppercase()) { "AUTO" -> 0x00; "COOL" -> 0x02; "DRY" -> 0x03; "FAN" -> 0x04; else -> 0x02 }
        val fanCode = when (fan) { 0 -> 0x20; 1 -> 0x40; 2 -> 0x30; 3 -> 0x50; else -> 0x70 }
        f[6] = fanCode or modeCode
        f[8] = if (swing) 0x0F else 0x08
        var xorVal = 0; for (i in 0..11) xorVal = xorVal xor f[i]
        xorVal = xorVal xor (f[12] and 0x0F)
        f[12] = ((((xorVal shr 4) xor (xorVal and 0x0F)) and 0x0F) shl 4) or (f[12] and 0x0F)
        return sendLsbPulseDistance(38000, 3800, 1900, 470, 470, 1400, f, "SHARP_AC(${if (power) "${temp}C" else "OFF"})")
    }
}

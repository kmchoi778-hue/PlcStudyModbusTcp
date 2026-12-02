package com.plcstudy.modbustcp

import java.io.IOException

/** Modbus 데이터 영역 */
enum class Area(val label: String, val base: Int, val isBit: Boolean) {
    COIL("코일 (0x)", 0, true),
    DISCRETE_INPUT("입력 접점 (1x)", 10000, true),
    INPUT_REGISTER("입력 레지스터 (3x)", 30000, false),
    HOLDING_REGISTER("홀딩 레지스터 (4x)", 40000, false)
}

/** 슬레이브가 가지고 있는 데이터 (주소 0 ~ size-1) */
class ModbusDataStore(val size: Int = 10000) {
    private val coils = BooleanArray(size)
    private val discreteInputs = BooleanArray(size)
    private val inputRegs = IntArray(size)
    private val holdingRegs = IntArray(size)

    fun inRange(start: Int, qty: Int): Boolean = start >= 0 && qty >= 1 && start + qty <= size

    @Synchronized
    fun get(area: Area, addr: Int): Int = when (area) {
        Area.COIL -> if (coils[addr]) 1 else 0
        Area.DISCRETE_INPUT -> if (discreteInputs[addr]) 1 else 0
        Area.INPUT_REGISTER -> inputRegs[addr]
        Area.HOLDING_REGISTER -> holdingRegs[addr]
    }

    @Synchronized
    fun set(area: Area, addr: Int, value: Int) {
        when (area) {
            Area.COIL -> coils[addr] = value != 0
            Area.DISCRETE_INPUT -> discreteInputs[addr] = value != 0
            Area.INPUT_REGISTER -> inputRegs[addr] = value and 0xFFFF
            Area.HOLDING_REGISTER -> holdingRegs[addr] = value and 0xFFFF
        }
    }

    @Synchronized
    fun readBits(area: Area, start: Int, qty: Int): BooleanArray =
        BooleanArray(qty) { i -> get(area, start + i) != 0 }

    @Synchronized
    fun readRegs(area: Area, start: Int, qty: Int): IntArray =
        IntArray(qty) { i -> get(area, start + i) }

    @Synchronized
    fun writeBits(area: Area, start: Int, values: BooleanArray) {
        for (i in values.indices) set(area, start + i, if (values[i]) 1 else 0)
    }

    @Synchronized
    fun writeRegs(area: Area, start: Int, values: IntArray) {
        for (i in values.indices) set(area, start + i, values[i])
    }
}

/** Modbus 예외 응답 */
class ModbusException(val functionCode: Int, val exceptionCode: Int) :
    IOException("Modbus 예외 응답 (FC$functionCode, 코드 $exceptionCode: ${describe(exceptionCode)})") {
    companion object {
        fun describe(code: Int): String = when (code) {
            1 -> "지원하지 않는 기능 코드"
            2 -> "잘못된 데이터 주소"
            3 -> "잘못된 데이터 값"
            4 -> "슬레이브 장치 오류"
            6 -> "슬레이브 사용 중"
            else -> "알 수 없는 오류"
        }
    }
}

internal fun u16(b: ByteArray, off: Int): Int =
    ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

internal fun putU16(b: ByteArray, off: Int, v: Int) {
    b[off] = ((v shr 8) and 0xFF).toByte()
    b[off + 1] = (v and 0xFF).toByte()
}

internal fun toHex(b: ByteArray): String =
    b.joinToString(" ") { String.format("%02X", it.toInt() and 0xFF) }

/** "1234", "-5", "0x04D2" 형식의 16비트 값 해석. 범위 밖이면 null */
internal fun parseWord(text: String): Int? {
    val t = text.trim()
    val v = if (t.startsWith("0x") || t.startsWith("0X")) t.substring(2).toIntOrNull(16) else t.toIntOrNull()
    if (v == null || v < -32768 || v > 65535) return null
    return v and 0xFFFF
}

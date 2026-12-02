package com.plcstudy.modbustcp

import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Modbus TCP 마스터(클라이언트).
 * 모든 함수는 네트워크를 사용하므로 백그라운드 스레드에서 호출해야 합니다.
 */
class ModbusMaster {

    @Volatile private var socket: Socket? = null
    private var tid = 0
    var timeoutMs = 2000
    var logger: ((String) -> Unit)? = null

    val isConnected: Boolean
        get() {
            val s = socket
            return s != null && s.isConnected && !s.isClosed
        }

    @Synchronized
    fun connect(host: String, port: Int) {
        close()
        val s = Socket()
        s.connect(InetSocketAddress(host, port), timeoutMs)
        s.soTimeout = timeoutMs
        s.tcpNoDelay = true
        socket = s
    }

    @Synchronized
    fun close() {
        val s = socket
        socket = null
        try { s?.close() } catch (e: Exception) { }
    }

    @Synchronized
    fun transact(unitId: Int, pdu: ByteArray): ByteArray {
        val s = socket ?: throw IOException("연결되어 있지 않습니다")
        try {
            tid = (tid + 1) and 0xFFFF
            val frame = ByteArray(7 + pdu.size)
            putU16(frame, 0, tid)
            putU16(frame, 2, 0)
            putU16(frame, 4, pdu.size + 1)
            frame[6] = unitId.toByte()
            System.arraycopy(pdu, 0, frame, 7, pdu.size)
            logger?.invoke("TX → ${toHex(frame)}")
            val out = s.getOutputStream()
            out.write(frame)
            out.flush()

            val ins = DataInputStream(s.getInputStream())
            while (true) {
                val header = ByteArray(7)
                ins.readFully(header)
                val rtid = u16(header, 0)
                val len = u16(header, 4)
                if (len < 2 || len > 254) throw IOException("응답 길이 오류: $len")
                val rpdu = ByteArray(len - 1)
                ins.readFully(rpdu)
                logger?.invoke("RX ← ${toHex(header + rpdu)}")
                if (rtid != tid) continue // 이전 요청의 늦은 응답은 버림
                val rfc = rpdu[0].toInt() and 0xFF
                if ((rfc and 0x80) != 0) {
                    val code = if (rpdu.size > 1) rpdu[1].toInt() and 0xFF else 0
                    throw ModbusException(rfc and 0x7F, code)
                }
                if (rfc != (pdu[0].toInt() and 0xFF)) throw IOException("기능 코드 불일치 (요청 ${pdu[0]}, 응답 $rfc)")
                return rpdu
            }
        } catch (e: ModbusException) {
            throw e
        } catch (e: IOException) {
            close() // 통신이 꼬였을 수 있으므로 다시 연결하도록 끊음
            throw e
        }
    }

    private fun req(fc: Int, a: Int, b: Int): ByteArray {
        val p = ByteArray(5)
        p[0] = fc.toByte()
        putU16(p, 1, a)
        putU16(p, 3, b)
        return p
    }

    /** FC01 / FC02 */
    fun readBits(unitId: Int, fc: Int, start: Int, qty: Int): BooleanArray {
        val r = transact(unitId, req(fc, start, qty))
        val bc = r[1].toInt() and 0xFF
        if (bc < (qty + 7) / 8 || r.size < 2 + bc) throw IOException("응답 데이터 길이 오류")
        return BooleanArray(qty) { i -> ((r[2 + i / 8].toInt() shr (i % 8)) and 1) == 1 }
    }

    /** FC03 / FC04 */
    fun readRegisters(unitId: Int, fc: Int, start: Int, qty: Int): IntArray {
        val r = transact(unitId, req(fc, start, qty))
        val bc = r[1].toInt() and 0xFF
        if (bc < qty * 2 || r.size < 2 + qty * 2) throw IOException("응답 데이터 길이 오류")
        return IntArray(qty) { i -> u16(r, 2 + i * 2) }
    }

    /** FC05 */
    fun writeSingleCoil(unitId: Int, addr: Int, on: Boolean) {
        transact(unitId, req(5, addr, if (on) 0xFF00 else 0x0000))
    }

    /** FC06 */
    fun writeSingleRegister(unitId: Int, addr: Int, value: Int) {
        transact(unitId, req(6, addr, value and 0xFFFF))
    }

    /** FC15 */
    fun writeMultipleCoils(unitId: Int, start: Int, values: BooleanArray) {
        val qty = values.size
        val bc = (qty + 7) / 8
        val p = ByteArray(6 + bc)
        p[0] = 15.toByte()
        putU16(p, 1, start)
        putU16(p, 3, qty)
        p[5] = bc.toByte()
        for (i in 0 until qty) {
            if (values[i]) {
                val idx = 6 + i / 8
                p[idx] = (p[idx].toInt() or (1 shl (i % 8))).toByte()
            }
        }
        transact(unitId, p)
    }

    /** FC16 */
    fun writeMultipleRegisters(unitId: Int, start: Int, values: IntArray) {
        val qty = values.size
        val p = ByteArray(6 + qty * 2)
        p[0] = 16.toByte()
        putU16(p, 1, start)
        putU16(p, 3, qty)
        p[5] = (qty * 2).toByte()
        for (i in 0 until qty) putU16(p, 6 + i * 2, values[i])
        transact(unitId, p)
    }
}

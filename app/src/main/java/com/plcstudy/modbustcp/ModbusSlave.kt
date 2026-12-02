package com.plcstudy.modbustcp

import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections

/**
 * Modbus TCP 슬레이브(서버).
 * 지원 기능 코드: 01, 02, 03, 04, 05, 06, 15, 16
 */
class ModbusSlave(private val store: ModbusDataStore, private val listener: Listener) {

    interface Listener {
        fun onLog(msg: String)
        fun onStatus(running: Boolean, clients: Int)
        fun onDataChanged()
    }

    /** -1 이면 모든 국번(Unit ID)에 응답 */
    @Volatile var unitIdFilter: Int = -1

    @Volatile var isRunning: Boolean = false
        private set

    @Volatile private var server: ServerSocket? = null
    private val clients = Collections.synchronizedList(mutableListOf<Socket>())

    fun start(port: Int) {
        if (isRunning) return
        isRunning = true
        Thread({ runServer(port) }, "modbus-server").start()
    }

    fun stop() {
        isRunning = false
        try { server?.close() } catch (e: Exception) { }
        closeAllClients()
    }

    private fun closeAllClients() {
        val list = synchronized(clients) { clients.toList() }
        for (c in list) {
            try { c.close() } catch (e: Exception) { }
        }
    }

    private fun runServer(port: Int) {
        val ss = ServerSocket()
        try {
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(port))
        } catch (e: Exception) {
            isRunning = false
            try { ss.close() } catch (x: Exception) { }
            listener.onLog("슬레이브 시작 실패 (포트 $port): ${e.message}")
            listener.onStatus(false, 0)
            return
        }
        server = ss
        listener.onLog("슬레이브 시작: 포트 $port 에서 마스터 접속 대기")
        listener.onStatus(true, 0)
        try {
            while (isRunning) {
                val c = ss.accept()
                if (clients.size >= MAX_CLIENTS) {
                    listener.onLog("접속 거부 (최대 ${MAX_CLIENTS}개): ${c.inetAddress.hostAddress}")
                    c.close()
                    continue
                }
                clients.add(c)
                listener.onLog("마스터 접속: ${c.inetAddress.hostAddress}:${c.port}")
                listener.onStatus(true, clients.size)
                Thread({ handleClient(c) }, "modbus-client").start()
            }
        } catch (e: IOException) {
            if (isRunning) listener.onLog("서버 오류: ${e.message}")
        } finally {
            isRunning = false
            try { ss.close() } catch (e: Exception) { }
            server = null
            closeAllClients()
            listener.onStatus(false, 0)
            listener.onLog("슬레이브 정지")
        }
    }

    private fun handleClient(sock: Socket) {
        val who = sock.inetAddress.hostAddress
        try {
            sock.tcpNoDelay = true
            val ins = DataInputStream(sock.getInputStream())
            val out = sock.getOutputStream()
            while (isRunning) {
                val header = ByteArray(7)
                ins.readFully(header)
                val tid = u16(header, 0)
                val pid = u16(header, 2)
                val len = u16(header, 4)
                val unit = header[6].toInt() and 0xFF
                if (len < 2 || len > 254) throw IOException("잘못된 길이 필드: $len")
                val pdu = ByteArray(len - 1)
                ins.readFully(pdu)
                listener.onLog("RX ← $who  ${toHex(header + pdu)}")

                if (pid != 0) {
                    listener.onLog("프로토콜 ID가 0이 아님 → 무시")
                    continue
                }
                val filter = unitIdFilter
                if (filter >= 0 && unit != filter) {
                    listener.onLog("국번 불일치 (요청 $unit / 설정 $filter) → 무시")
                    continue
                }

                val resp = process(pdu)
                val frame = ByteArray(7 + resp.size)
                putU16(frame, 0, tid)
                putU16(frame, 2, 0)
                putU16(frame, 4, resp.size + 1)
                frame[6] = unit.toByte()
                System.arraycopy(resp, 0, frame, 7, resp.size)
                out.write(frame)
                out.flush()
                listener.onLog("TX → $who  ${toHex(frame)}")
            }
        } catch (e: EOFException) {
            // 상대가 연결을 끊음
        } catch (e: IOException) {
            if (isRunning) listener.onLog("통신 종료 ($who): ${e.message}")
        } finally {
            try { sock.close() } catch (e: Exception) { }
            clients.remove(sock)
            listener.onLog("마스터 접속 해제: $who")
            listener.onStatus(isRunning, clients.size)
        }
    }

    private fun exc(fc: Int, code: Int): ByteArray =
        byteArrayOf((fc or 0x80).toByte(), code.toByte())

    private fun process(pdu: ByteArray): ByteArray {
        val fc = pdu[0].toInt() and 0xFF
        return try {
            when (fc) {
                1, 2 -> {
                    val start = u16(pdu, 1)
                    val qty = u16(pdu, 3)
                    if (qty < 1 || qty > 2000) return exc(fc, 3)
                    if (!store.inRange(start, qty)) return exc(fc, 2)
                    val area = if (fc == 1) Area.COIL else Area.DISCRETE_INPUT
                    val bits = store.readBits(area, start, qty)
                    val bc = (qty + 7) / 8
                    val r = ByteArray(2 + bc)
                    r[0] = fc.toByte()
                    r[1] = bc.toByte()
                    for (i in 0 until qty) {
                        if (bits[i]) {
                            val idx = 2 + i / 8
                            r[idx] = (r[idx].toInt() or (1 shl (i % 8))).toByte()
                        }
                    }
                    r
                }
                3, 4 -> {
                    val start = u16(pdu, 1)
                    val qty = u16(pdu, 3)
                    if (qty < 1 || qty > 125) return exc(fc, 3)
                    if (!store.inRange(start, qty)) return exc(fc, 2)
                    val area = if (fc == 3) Area.HOLDING_REGISTER else Area.INPUT_REGISTER
                    val regs = store.readRegs(area, start, qty)
                    val r = ByteArray(2 + qty * 2)
                    r[0] = fc.toByte()
                    r[1] = (qty * 2).toByte()
                    for (i in 0 until qty) putU16(r, 2 + i * 2, regs[i])
                    r
                }
                5 -> {
                    val addr = u16(pdu, 1)
                    val v = u16(pdu, 3)
                    if (v != 0xFF00 && v != 0x0000) return exc(fc, 3)
                    if (!store.inRange(addr, 1)) return exc(fc, 2)
                    store.set(Area.COIL, addr, if (v == 0xFF00) 1 else 0)
                    listener.onDataChanged()
                    pdu.copyOf(5)
                }
                6 -> {
                    val addr = u16(pdu, 1)
                    val v = u16(pdu, 3)
                    if (!store.inRange(addr, 1)) return exc(fc, 2)
                    store.set(Area.HOLDING_REGISTER, addr, v)
                    listener.onDataChanged()
                    pdu.copyOf(5)
                }
                15 -> {
                    val start = u16(pdu, 1)
                    val qty = u16(pdu, 3)
                    val bc = pdu[5].toInt() and 0xFF
                    if (qty < 1 || qty > 1968 || bc != (qty + 7) / 8 || pdu.size < 6 + bc) return exc(fc, 3)
                    if (!store.inRange(start, qty)) return exc(fc, 2)
                    val bits = BooleanArray(qty) { i -> ((pdu[6 + i / 8].toInt() shr (i % 8)) and 1) == 1 }
                    store.writeBits(Area.COIL, start, bits)
                    listener.onDataChanged()
                    pdu.copyOf(5)
                }
                16 -> {
                    val start = u16(pdu, 1)
                    val qty = u16(pdu, 3)
                    val bc = pdu[5].toInt() and 0xFF
                    if (qty < 1 || qty > 123 || bc != qty * 2 || pdu.size < 6 + bc) return exc(fc, 3)
                    if (!store.inRange(start, qty)) return exc(fc, 2)
                    val values = IntArray(qty) { i -> u16(pdu, 6 + i * 2) }
                    store.writeRegs(Area.HOLDING_REGISTER, start, values)
                    listener.onDataChanged()
                    pdu.copyOf(5)
                }
                else -> exc(fc, 1)
            }
        } catch (e: IndexOutOfBoundsException) {
            exc(fc, 3)
        }
    }

    companion object {
        const val MAX_CLIENTS = 8
    }
}

package com.plcstudy.modbustcp

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.net.Inet4Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())

    // ---------- 슬레이브 ----------
    private val store = ModbusDataStore()
    private lateinit var slave: ModbusSlave
    private var viewArea = Area.HOLDING_REGISTER
    private var viewStart = 0
    private val listItems = ArrayList<String>()
    private lateinit var listAdapter: ArrayAdapter<String>
    @Volatile private var refreshPending = false

    // ---------- 마스터 ----------
    private val master = ModbusMaster()
    private val masterExec: ExecutorService = Executors.newSingleThreadExecutor()
    @Volatile private var masterBusy = false

    private data class Fn(val code: Int, val label: String)

    private val functions = listOf(
        Fn(1, "FC01  코일 읽기 (0x)"),
        Fn(2, "FC02  입력 접점 읽기 (1x)"),
        Fn(3, "FC03  홀딩 레지스터 읽기 (4x)"),
        Fn(4, "FC04  입력 레지스터 읽기 (3x)"),
        Fn(5, "FC05  코일 1개 쓰기"),
        Fn(6, "FC06  레지스터 1개 쓰기"),
        Fn(15, "FC15  코일 여러 개 쓰기"),
        Fn(16, "FC16  레지스터 여러 개 쓰기")
    )

    // ---------- 로그 ----------
    @Volatile private var logEnabled = true
    private val logLines = ArrayDeque<String>()
    private var logUpdatePending = false
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.KOREA)

    // ---------- 뷰 ----------
    private lateinit var panelMaster: View
    private lateinit var panelSlave: View
    private lateinit var txtLog: TextView
    private lateinit var scrollLog: ScrollView

    private lateinit var edtHost: EditText
    private lateinit var edtPort: EditText
    private lateinit var edtUnit: EditText
    private lateinit var txtMasterConn: TextView
    private lateinit var spFunction: Spinner
    private lateinit var edtStart: EditText
    private lateinit var edtQty: EditText
    private lateinit var edtValues: EditText
    private lateinit var chkPoll: CheckBox
    private lateinit var edtInterval: EditText
    private lateinit var txtResult: TextView

    private lateinit var edtSlavePort: EditText
    private lateinit var edtSlaveUnit: EditText
    private lateinit var btnSlaveStart: Button
    private lateinit var txtSlaveStatus: TextView
    private lateinit var edtViewStart: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        applySystemBarInsets()

        panelMaster = findViewById(R.id.panelMaster)
        panelSlave = findViewById(R.id.panelSlave)
        txtLog = findViewById(R.id.txtLog)
        scrollLog = findViewById(R.id.scrollLog)

        // 모드 전환 (두 모드는 동시에 동작할 수 있고, 화면만 바뀜)
        findViewById<RadioGroup>(R.id.rgMode).setOnCheckedChangeListener { _, checkedId ->
            val isMaster = checkedId == R.id.rbMaster
            panelMaster.visibility = if (isMaster) View.VISIBLE else View.GONE
            panelSlave.visibility = if (isMaster) View.GONE else View.VISIBLE
            if (!isMaster) updateSlaveStatus(slave.isRunning, -1)
        }

        // 로그
        val chkLog = findViewById<CheckBox>(R.id.chkLog)
        chkLog.setOnCheckedChangeListener { _, checked -> logEnabled = checked }
        findViewById<Button>(R.id.btnClearLog).setOnClickListener {
            logLines.clear()
            txtLog.text = ""
        }

        setupMaster()
        setupSlave()
    }

    /**
     * Android 15 이상은 앱 화면이 상태바·내비게이션바 밑까지 그려짐(edge-to-edge).
     * 제목줄은 상태바 높이만큼, 본문은 내비게이션바·키보드 높이만큼 여백을 더해 가려지지 않게 함.
     */
    private fun applySystemBarInsets() {
        if (Build.VERSION.SDK_INT < 35) return
        val root = findViewById<View>(R.id.rootLayout)
        val header = findViewById<View>(R.id.txtHeader)
        val content = findViewById<View>(R.id.contentRoot)
        val headerTop = header.paddingTop
        val padL = content.paddingLeft
        val padR = content.paddingRight
        val padB = content.paddingBottom
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            header.setPadding(header.paddingLeft, headerTop + bars.top, header.paddingRight, header.paddingBottom)
            content.setPadding(padL + bars.left, content.paddingTop, padR + bars.right, padB + maxOf(bars.bottom, ime.bottom))
            WindowInsets.CONSUMED
        }
        root.requestApplyInsets()
    }

    // =====================================================================
    // 마스터
    // =====================================================================
    private fun setupMaster() {
        edtHost = findViewById(R.id.edtHost)
        edtPort = findViewById(R.id.edtPort)
        edtUnit = findViewById(R.id.edtUnit)
        txtMasterConn = findViewById(R.id.txtMasterConn)
        spFunction = findViewById(R.id.spFunction)
        edtStart = findViewById(R.id.edtStart)
        edtQty = findViewById(R.id.edtQty)
        edtValues = findViewById(R.id.edtValues)
        chkPoll = findViewById(R.id.chkPoll)
        edtInterval = findViewById(R.id.edtInterval)
        txtResult = findViewById(R.id.txtResult)

        master.logger = { log(it) }

        val fnAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, functions.map { it.label })
        fnAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spFunction.adapter = fnAdapter
        spFunction.setSelection(2) // FC03

        findViewById<Button>(R.id.btnConnect).setOnClickListener {
            val host = edtHost.text.toString().trim()
            val port = edtPort.text.toString().toIntOrNull()
            if (host.isEmpty() || port == null || port !in 1..65535) {
                toast("IP 주소와 포트를 확인하세요")
                return@setOnClickListener
            }
            txtMasterConn.text = "… 연결 중"
            masterExec.execute {
                try {
                    master.connect(host, port)
                    log("연결 성공: $host:$port")
                } catch (e: Exception) {
                    log("연결 실패: ${e.message ?: e.javaClass.simpleName}")
                }
                main.post { updateMasterConn() }
            }
        }

        findViewById<Button>(R.id.btnDisconnect).setOnClickListener {
            chkPoll.isChecked = false
            masterExec.execute {
                master.close()
                log("연결 끊음")
                main.post { updateMasterConn() }
            }
        }

        findViewById<Button>(R.id.btnExecute).setOnClickListener { executeMaster() }

        chkPoll.setOnCheckedChangeListener { _, checked ->
            main.removeCallbacks(pollRunnable)
            if (checked) main.post(pollRunnable)
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!chkPoll.isChecked) return
            executeMaster()
            val interval = (edtInterval.text.toString().toIntOrNull() ?: 1000).coerceAtLeast(100)
            main.postDelayed(this, interval.toLong())
        }
    }

    private fun updateMasterConn() {
        txtMasterConn.text = if (master.isConnected) "● 연결됨" else "○ 끊김"
    }

    private fun stopPollWithMessage(msg: String) {
        if (chkPoll.isChecked) chkPoll.isChecked = false
        toast(msg)
    }

    private fun parseValues(text: String, bits: Boolean): List<Int>? {
        val tokens = text.split(Regex("[,\\s]+")).map { it.trim() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return null
        val out = ArrayList<Int>()
        for (t in tokens) {
            val v: Int = if (bits) {
                when (t.lowercase()) {
                    "1", "on", "true" -> 1
                    "0", "off", "false" -> 0
                    else -> return null
                }
            } else {
                parseWord(t) ?: return null
            }
            out.add(v)
        }
        return out
    }

    private fun executeMaster() {
        if (masterBusy) return

        val host = edtHost.text.toString().trim()
        val port = edtPort.text.toString().toIntOrNull()
        val unit = edtUnit.text.toString().toIntOrNull()
        val start = edtStart.text.toString().toIntOrNull()
        val qty = edtQty.text.toString().toIntOrNull() ?: 0
        val fc = functions[spFunction.selectedItemPosition].code

        if (host.isEmpty() || port == null || port !in 1..65535) { stopPollWithMessage("IP 주소와 포트를 확인하세요"); return }
        if (unit == null || unit !in 0..255) { stopPollWithMessage("국번은 0~255 입니다"); return }
        if (start == null || start !in 0..65535) { stopPollWithMessage("시작 주소는 0~65535 입니다"); return }

        var values: List<Int> = emptyList()
        when (fc) {
            1, 2 -> if (qty !in 1..2000) { stopPollWithMessage("비트 읽기 개수는 1~2000 입니다"); return }
            3, 4 -> if (qty !in 1..125) { stopPollWithMessage("레지스터 읽기 개수는 1~125 입니다"); return }
            5, 6, 15, 16 -> {
                val isBit = fc == 5 || fc == 15
                val parsed = parseValues(edtValues.text.toString(), isBit)
                if (parsed == null) {
                    stopPollWithMessage(if (isBit) "쓰기 값을 1/0 으로 입력하세요" else "쓰기 값을 숫자로 입력하세요 (-32768~65535, 0x 가능)")
                    return
                }
                values = if (fc == 15 || fc == 16) {
                    // 값 1개 → '개수'만큼 같은 값으로 채움 / 값 여러 개 → 개수와 일치해야 함
                    val n = if (qty >= 1) qty else parsed.size
                    when {
                        parsed.size == 1 -> List(n) { parsed[0] }
                        parsed.size == n -> parsed
                        else -> {
                            stopPollWithMessage("쓰기 값 ${parsed.size}개와 개수 ${n}이(가) 다릅니다.\n값을 1개만 넣으면 개수만큼 같은 값으로 씁니다.")
                            return
                        }
                    }
                } else {
                    parsed
                }
                if (fc == 15 && values.size > 1968) { stopPollWithMessage("코일은 최대 1968개"); return }
                if (fc == 16 && values.size > 123) { stopPollWithMessage("레지스터는 최대 123개"); return }
            }
        }

        masterBusy = true
        val writeValues = values
        masterExec.execute {
            val result: String = try {
                if (!master.isConnected) {
                    master.connect(host, port)
                    log("연결 성공: $host:$port")
                }
                when (fc) {
                    1, 2 -> formatBits(fc, start, master.readBits(unit, fc, start, qty))
                    3, 4 -> formatRegs(fc, start, master.readRegisters(unit, fc, start, qty))
                    5 -> {
                        val on = writeValues[0] != 0
                        master.writeSingleCoil(unit, start, on)
                        "FC05 쓰기 완료\n코일 [$start] ← ${if (on) "ON" else "OFF"}"
                    }
                    6 -> {
                        master.writeSingleRegister(unit, start, writeValues[0])
                        "FC06 쓰기 완료\n레지스터 [$start] ← ${writeValues[0]} (0x${String.format("%04X", writeValues[0])})"
                    }
                    15 -> {
                        master.writeMultipleCoils(unit, start, BooleanArray(writeValues.size) { writeValues[it] != 0 })
                        "FC15 쓰기 완료\n코일 [$start] ~ [${start + writeValues.size - 1}] (${writeValues.size}개)"
                    }
                    16 -> {
                        master.writeMultipleRegisters(unit, start, writeValues.toIntArray())
                        "FC16 쓰기 완료\n레지스터 [$start] ~ [${start + writeValues.size - 1}] (${writeValues.size}개)"
                    }
                    else -> "지원하지 않는 기능"
                }
            } catch (e: ModbusException) {
                "⚠ ${e.message}"
            } catch (e: Exception) {
                master.close()
                "⚠ 통신 오류: ${e.message ?: e.javaClass.simpleName}"
            }
            val now = System.currentTimeMillis()
            main.post {
                masterBusy = false
                txtResult.text = "[${timeFmt.format(Date(now))}]\n$result"
                updateMasterConn()
            }
        }
    }

    private fun formatBits(fc: Int, start: Int, bits: BooleanArray): String {
        val base = if (fc == 1) 0 else 10000
        val sb = StringBuilder("번호     주소   상태\n")
        for (i in bits.indices) {
            sb.append(String.format("%05d  [%4d]  %s\n", base + start + i + 1, start + i, if (bits[i]) "ON  ●" else "OFF ○"))
        }
        return sb.toString().trimEnd()
    }

    private fun formatRegs(fc: Int, start: Int, regs: IntArray): String {
        val base = if (fc == 3) 40000 else 30000
        val sb = StringBuilder("번호     주소   부호없음  부호있음    HEX\n")
        for (i in regs.indices) {
            val v = regs[i]
            sb.append(String.format("%05d  [%4d]  %6d   %6d   0x%04X\n", base + start + i + 1, start + i, v, v.toShort().toInt(), v))
        }
        return sb.toString().trimEnd()
    }

    // =====================================================================
    // 슬레이브
    // =====================================================================
    private fun setupSlave() {
        edtSlavePort = findViewById(R.id.edtSlavePort)
        edtSlaveUnit = findViewById(R.id.edtSlaveUnit)
        btnSlaveStart = findViewById(R.id.btnSlaveStart)
        txtSlaveStatus = findViewById(R.id.txtSlaveStatus)
        edtViewStart = findViewById(R.id.edtViewStart)

        slave = ModbusSlave(store, object : ModbusSlave.Listener {
            override fun onLog(msg: String) {
                log(msg)
            }

            override fun onStatus(running: Boolean, clients: Int) {
                main.post { updateSlaveStatus(running, clients) }
            }

            override fun onDataChanged() {
                scheduleSlaveRefresh()
            }
        })

        btnSlaveStart.setOnClickListener {
            if (slave.isRunning) {
                slave.stop()
                return@setOnClickListener
            }
            val port = edtSlavePort.text.toString().toIntOrNull()
            if (port == null || port !in 1..65535) {
                toast("포트 번호를 확인하세요")
                return@setOnClickListener
            }
            val unitText = edtSlaveUnit.text.toString().trim()
            val unit = if (unitText.isEmpty()) -1 else unitText.toIntOrNull()
            if (unit == null || unit > 255) {
                toast("국번은 0~255 (비우면 모든 국번에 응답)")
                return@setOnClickListener
            }
            slave.unitIdFilter = unit
            slave.start(port)
        }

        // 데이터 영역 선택
        val spArea = findViewById<Spinner>(R.id.spArea)
        val areaAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, Area.values().map { it.label })
        areaAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        spArea.adapter = areaAdapter
        spArea.setSelection(Area.HOLDING_REGISTER.ordinal)
        spArea.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                viewArea = Area.values()[position]
                refreshSlaveList()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        findViewById<Button>(R.id.btnViewGo).setOnClickListener {
            val s = edtViewStart.text.toString().toIntOrNull()
            if (s == null || s < 0 || s >= store.size) {
                toast("시작 주소는 0~${store.size - 1}")
                return@setOnClickListener
            }
            viewStart = s
            refreshSlaveList()
        }

        val listView = findViewById<ListView>(R.id.listSlave)
        listAdapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, listItems) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                v.typeface = Typeface.MONOSPACE
                v.textSize = 15f
                v.minHeight = 0
                v.setPadding(12, 14, 12, 14)
                return v
            }
        }
        listView.adapter = listAdapter
        listView.setOnItemClickListener { _, _, position, _ ->
            val addr = viewStart + position
            if (viewArea.isBit) {
                store.set(viewArea, addr, if (store.get(viewArea, addr) != 0) 0 else 1)
                refreshSlaveList()
            } else {
                showEditDialog(viewArea, addr)
            }
        }

        refreshSlaveList()
        updateSlaveStatus(false, 0)
    }

    private fun refreshSlaveList() {
        listItems.clear()
        val end = minOf(viewStart + VIEW_COUNT, store.size)
        for (a in viewStart until end) {
            val v = store.get(viewArea, a)
            val no = viewArea.base + a + 1
            listItems.add(
                if (viewArea.isBit) String.format("%05d  [%4d]  %s", no, a, if (v != 0) "ON  ●" else "OFF ○")
                else String.format("%05d  [%4d]  %6d  0x%04X", no, a, v.toShort().toInt(), v)
            )
        }
        listAdapter.notifyDataSetChanged()
    }

    private fun scheduleSlaveRefresh() {
        if (refreshPending) return
        refreshPending = true
        main.postDelayed({
            refreshPending = false
            refreshSlaveList()
        }, 200)
    }

    private fun showEditDialog(area: Area, addr: Int) {
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_TEXT
        input.setText(store.get(area, addr).toShort().toString())
        input.selectAll()
        AlertDialog.Builder(this)
            .setTitle("${area.label}  [$addr] 값 변경")
            .setMessage("10진수 (-32768 ~ 65535) 또는 16진수 (예: 0x1234)")
            .setView(input)
            .setPositiveButton("확인") { _, _ ->
                val v = parseWord(input.text.toString())
                if (v == null) {
                    toast("값 형식이 올바르지 않습니다")
                } else {
                    store.set(area, addr, v)
                    refreshSlaveList()
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    /** clients 가 -1 이면 접속 수 표시는 유지하지 않고 현재 상태만 갱신 */
    private var lastClients = 0

    private fun updateSlaveStatus(running: Boolean, clients: Int) {
        if (clients >= 0) lastClients = clients
        btnSlaveStart.text = if (running) "정지" else "시작"
        edtSlavePort.isEnabled = !running
        edtSlaveUnit.isEnabled = !running
        val ip = localIpAddresses()
        txtSlaveStatus.text = if (running) {
            "● 실행 중  내 IP: $ip  포트: ${edtSlavePort.text}  접속: ${lastClients}개"
        } else {
            "○ 정지됨  내 IP: $ip"
        }
        txtSlaveStatus.setTextColor(if (running) 0xFF2E7D32.toInt() else 0xFF757575.toInt())
        if (running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun localIpAddresses(): String {
        val list = ArrayList<String>()
        try {
            val nis = NetworkInterface.getNetworkInterfaces() ?: return "-"
            for (ni in Collections.list(nis)) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in Collections.list(ni.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        addr.hostAddress?.let { list.add(it) }
                    }
                }
            }
        } catch (e: Exception) {
            // 무시
        }
        return if (list.isEmpty()) "-" else list.joinToString(", ")
    }

    // =====================================================================
    // 공통
    // =====================================================================
    private fun log(msg: String) {
        if (!logEnabled) return
        val now = System.currentTimeMillis()
        main.post {
            logLines.addLast("${timeFmt.format(Date(now))}  $msg")
            while (logLines.size > MAX_LOG_LINES) logLines.removeFirst()
            if (!logUpdatePending) {
                logUpdatePending = true
                main.postDelayed({
                    logUpdatePending = false
                    txtLog.text = logLines.joinToString("\n")
                    scrollLog.post { scrollLog.fullScroll(View.FOCUS_DOWN) }
                }, 100)
            }
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        slave.stop()
        masterExec.execute { master.close() }
        masterExec.shutdown()
        super.onDestroy()
    }

    companion object {
        const val VIEW_COUNT = 100
        const val MAX_LOG_LINES = 300
    }
}

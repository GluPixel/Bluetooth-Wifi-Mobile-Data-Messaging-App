package com.example.meshchat

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.Build
import android.os.ParcelUuid
import mesh.Node
import mesh.Packet
import mesh.Routes
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Bluetooth LE transport for mesh.Node. Every phone is BOTH a GATT server (advertises, accepts writes,
 * sends notifications) and a GATT client (scans, connects). One connection carries frames both ways.
 * Only ONE side of each pair connects (the one with the lower id), and links ask for a big MTU and
 * fast connection settings. All Node/state access happens on the single `io` thread.
 */
@SuppressLint("MissingPermission") // the Activity requests permissions before calling start()
@Suppress("DEPRECATION")           // old characteristic APIs work on every Android version we target
class BleMesh(
    private val context: Context,
    private val routes: Routes,
    private val onMessage: (Packet, String) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onLinkUp: () -> Unit = {},
    private val onLinks: (Int) -> Unit = {},
    private val onSpray: (String, Int) -> Unit = { _, _ -> },
) {
    companion object {
        // Changing these makes older app versions invisible to this one, so mixed versions can't garble each other.
        val SERVICE: UUID = UUID.fromString("7d1c0a62-5f4e-4c3e-9a57-0b6f1c2e8d11")
        val CHAR: UUID = UUID.fromString("7d1c0a63-5f4e-4c3e-9a57-0b6f1c2e8d11")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val DEFAULT_FRAME = 20   // ATT default MTU (23) minus 3: the safe size before negotiation
        // 502 = exactly two full LL packets (244 + 251 bytes) after the ATT header. 512/517 wastes a
        // third PDU, so benchmark and request 502 first, and fall back to whatever the phone grants.
        const val WANT_MTU = 502
        const val MAX_FRAME = 499      // negotiated MTU minus 3
        const val MAX_LINKS = 6        // Android allows about 7 simultaneous BLE connections
        const val COMPANY = 0xFFFF     // manufacturer-data id: our rotating 16-byte radio id (scan response)
        const val COMPANY_LEGACY = 0xFFFE // static 4-byte id, only advertised when "visible to older builds" is on
        const val EPH_ID_LEN = 16
        const val ROTATE_MS = 15 * 60_000L // new radio id every 15 minutes: no long-term tracking by the advert
        const val SCAN_ON_MS = 3_000L   // scan 3s ...
        const val SCAN_OFF_MS = 15_000L // ... then rest 15s, to save battery on a always-on service
    }

    private val io = Executors.newSingleThreadScheduledExecutor()
    private val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = manager.adapter

    private var server: BluetoothGattServer? = null
    private var serverChar: BluetoothGattCharacteristic? = null
    private val gatts = HashMap<String, BluetoothGatt>()   // our outgoing connections, by address
    private val channels = HashMap<String, Channel>()      // "c:addr" (we are client) or "s:addr" (we are server)
    private val clientMtu = HashMap<String, Int>()
    private val serverMtu = HashMap<String, Int>()
    private val discovering = HashSet<String>()
    private val waiting = HashSet<String>()
    private val framesOut = AtomicInteger()
    private val framesIn = AtomicInteger()
    @Volatile private var scanGen = 0
    @Volatile private var radioStarted = false
    @Volatile private var foreground = true
    @Volatile private var useUnfilteredScan = false
    private val rnd = SecureRandom()
    @Volatile private var advertId = newAdvertId()
    @Volatile private var legacyVisible = false
    private var rotation: java.util.concurrent.ScheduledFuture<*>? = null
    private val rssi = ConcurrentHashMap<String, Int>()

    private val node = Node(
        routes, DEFAULT_FRAME,
        Node.Link { peer, frame -> channels[peer]?.enqueue(frame) },
        Node.Inbox { p, from -> onMessage(p, from) },
    ).also { it.setSprayListener(Node.Spray { packetId, couriers -> onSpray(packetId, couriers) }) }

    private fun newAdvertId(): ByteArray = ByteArray(EPH_ID_LEN).also { rnd.nextBytes(it) }

    fun diag(): String =
        "links ${channels.size} \u00b7 frame $MAX_FRAME (mtu target $WANT_MTU) \u00b7 frames out ${framesOut.get()} in ${framesIn.get()} \u00b7 packets ok ${node.packetsOk} bad ${node.packetsBad} \u00b7 carrying ${node.stored()} (${node.storedBytes() / 1024} KB)"

    /** Signal strength last seen from the phone on this link; -127 when unknown. */
    fun rssiFor(link: String): Int = rssi[link.removePrefix("c:").removePrefix("s:")] ?: -127

    /** A verified packet from this key arrived straight from that link (called on the radio thread). */
    fun learnDirect(pub: ByteArray, link: String) {
        guarded("direct link") { node.learnDirect(pub, link) }
    }

    /** Older builds can only find us by the static id, which puts our key on the air. Off by default. */
    fun setLegacyVisible(v: Boolean) {
        legacyVisible = v
        io.execute(Runnable { guarded("advertising") { startAdvertising() } })
    }

    private fun frameFor(mtu: Int) = (mtu - 3).coerceIn(DEFAULT_FRAME, MAX_FRAME)

    /**
     * An uncaught exception on any thread kills the whole app, and Bluetooth callbacks arrive on
     * threads we do not own. Everything that runs off the main thread goes through this guard, so a
     * radio, permission or database hiccup is logged instead of closing Halo.
     */
    private fun guarded(what: String, body: () -> Unit) {
        try {
            body()
        } catch (t: Throwable) {
            try { onStatus("$what failed: ${t.javaClass.simpleName}") } catch (_: Throwable) { }
        }
    }

    /** BLE allows one operation in flight per connection, so frames wait in a queue. */
    private inner class Channel(val write: (ByteArray) -> Boolean) {
        private val queue = ArrayDeque<ByteArray>()
        private var busy = false
        var dead = false
        fun enqueue(f: ByteArray) { queue.addLast(f); pump() }
        fun done() { busy = false; pump() }
        private fun pump() {
            if (busy || dead) return
            val f = queue.firstOrNull() ?: return
            busy = true
            if (write(f)) { queue.removeFirst(); framesOut.incrementAndGet() }
            else {
                busy = false
                io.schedule(Runnable { guarded("ble write") { pump() } }, 50, TimeUnit.MILLISECONDS) // stack busy: retry
            }
        }
    }

    /** recipient == null means "everyone nearby": announces and the public room are broadcasts. Returns the packet id. */
    fun send(recipient: ByteArray?, payload: ByteArray?): String? {
        if (payload == null) return null
        val id = ByteArray(Packet.ID_LEN).also { rnd.nextBytes(it) }
        io.execute(Runnable { guarded("send") { node.send(id, recipient, payload) } })
        return id.joinToString("") { "%02x".format(it) }
    }

    /** Typing/presence: one hop, never stored or replayed. */
    fun sendEphemeral(recipient: ByteArray?, payload: ByteArray?) {
        if (payload == null) return
        io.execute(Runnable { guarded("send") { node.sendEphemeral(recipient, payload) } })
    }

    fun start() {
        try {
            startRadio()
        } catch (t: Throwable) {
            try { onStatus("Bluetooth start failed: ${t.javaClass.simpleName}") } catch (_: Throwable) { }
        }
    }

    fun ensureStarted() {
        if (!radioStarted) start()
    }

    fun setForeground(fg: Boolean) {
        if (foreground == fg) return
        foreground = fg
        if (radioStarted && fg) rescanNow()
    }

    fun rescanNow() {
        if (!radioStarted) { start(); return }
        io.execute(Runnable {
            guarded("rescan") {
                scanGen++
                scanCycle(scanGen)
            }
        })
    }

    private fun startRadio() {
        val a = adapter
        if (a == null || !a.isEnabled) { radioStarted = false; onStatus("Bluetooth is off"); return }
        if (radioStarted) return
        radioStarted = true
        io.execute(Runnable {
            guarded("gatt server") {
                if (server == null) {
                    server = manager.openGattServer(context, serverCb)
                    val ch = BluetoothGattCharacteristic(
                        CHAR,
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or
                            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                        BluetoothGattCharacteristic.PERMISSION_WRITE,
                    )
                    ch.addDescriptor(
                        BluetoothGattDescriptor(CCCD, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE)
                    )
                    serverChar = ch
                    val svc = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
                    svc.addCharacteristic(ch)
                    server?.addService(svc)
                }
                startAdvertising()
                rotation?.cancel(false)
                rotation = io.scheduleAtFixedRate(Runnable {
                    guarded("rotate") {
                        advertId = newAdvertId()
                        startAdvertising()
                    }
                }, ROTATE_MS, ROTATE_MS, TimeUnit.MILLISECONDS)
                scanGen++
                scanCycle(scanGen)
                onStatus("looking for nearby phones")
            }
        })
    }

    /**
     * The advert carries only the service id. The 16-byte radio id that decides which side connects
     * travels in the scan response and changes every 15 minutes, so the advert cannot be used to
     * follow one phone around. The static 4-byte id older builds expect is added only when the user
     * turns "visible to older builds" on.
     */
    private fun startAdvertising() {
        val adv = adapter?.bluetoothLeAdvertiser
        if (adv == null) { onStatus("this phone can't advertise over BLE"); return }
        try {
            adv.stopAdvertising(advCb)
            adv.startAdvertising(
                AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setConnectable(true).build(),
                AdvertiseData.Builder().setIncludeDeviceName(false)
                    .addServiceUuid(ParcelUuid(SERVICE))
                    .apply { if (legacyVisible) addManufacturerData(COMPANY_LEGACY, routes.identity().hash) }
                    .build(),
                AdvertiseData.Builder().setIncludeDeviceName(false)
                    .addManufacturerData(COMPANY, advertId).build(),
                advCb,
            )
        } catch (t: Throwable) {
            onStatus("advertising failed: ${t.javaClass.simpleName}")
        }
    }

    /** 5s on / 4s off when the app is open, 3s on / 15s off in the background. */
    private fun scanCycle(gen: Int) {
        if (gen != scanGen || !radioStarted) return
        val a = adapter ?: return
        if (!a.isEnabled) { radioStarted = false; onStatus("Bluetooth is off"); return }
        val onMs = if (foreground) 5_000L else SCAN_ON_MS
        val offMs = if (foreground) 4_000L else SCAN_OFF_MS
        try {
            val scanner = a.bluetoothLeScanner
            if (scanner == null) {
                onStatus("this phone can't scan over BLE")
            } else {
                try { scanner.stopScan(scanCb) } catch (_: Throwable) {}
                val filters = if (useUnfilteredScan) null else listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build())
                scanner.startScan(
                    filters,
                    ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                    scanCb,
                )
            }
        } catch (t: Throwable) {
            onStatus("scan start failed: ${t.javaClass.simpleName}")
        }
        io.schedule(Runnable {
            guarded("scan stop") {
                if (gen != scanGen) return@guarded
                try { a.bluetoothLeScanner?.stopScan(scanCb) } catch (_: Throwable) {}
            }
        }, onMs, TimeUnit.MILLISECONDS)
        io.schedule(Runnable { guarded("scan cycle") { scanCycle(gen) } }, onMs + offMs, TimeUnit.MILLISECONDS)
    }

    fun stop() {
        radioStarted = false
        scanGen++
        rotation?.cancel(false)
        rotation = null
        rssi.clear()
        try {
            adapter?.bluetoothLeScanner?.stopScan(scanCb)
            adapter?.bluetoothLeAdvertiser?.stopAdvertising(advCb)
        } catch (_: Throwable) {
        }
        io.execute(Runnable {
            guarded("bluetooth stop") {
                gatts.values.forEach { it.close() }; gatts.clear()
                channels.values.forEach { it.dead = true }; channels.clear()
                clientMtu.clear(); serverMtu.clear(); discovering.clear(); waiting.clear()
                onLinks(0)
                server?.close(); server = null
            }
        })
    }
    // ---- advertising / scanning ----
    private val advCb = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) {
            guarded("advertising") { onStatus("advertising failed ($errorCode)") }
        }
    }
    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, r: ScanResult) {
            handleScanResult(r)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            for (r in results) handleScanResult(r)
        }

        override fun onScanFailed(errorCode: Int) {
            guarded("scan") {
                onStatus("scan failed ($errorCode)")
                if (!useUnfilteredScan && (errorCode == SCAN_FAILED_FEATURE_UNSUPPORTED || errorCode == SCAN_FAILED_INTERNAL_ERROR)) {
                    useUnfilteredScan = true
                    rescanNow()
                }
            }
        }
    }

    private fun handleScanResult(r: ScanResult) {
        guarded("scan") {
            val rec = r.scanRecord
            if (useUnfilteredScan) {
                val hasSvc = rec?.serviceUuids?.any { it.uuid == SERVICE } == true
                val hasComp = rec?.getManufacturerSpecificData(COMPANY) != null || rec?.getManufacturerSpecificData(COMPANY_LEGACY) != null
                if (!hasSvc && !hasComp) return@guarded
            }
            val d = r.device
            val theirs = rec?.getManufacturerSpecificData(COMPANY)
            rssi[d.address] = r.rssi
            io.execute(Runnable { guarded("connect") { maybeConnect(d, theirs) } })
        }
    }

    private fun compare(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
            if (d != 0) return d
        }
        return 0
    }

    private fun maybeConnect(dev: BluetoothDevice, theirs: ByteArray?) {
        val a = dev.address
        if (gatts.containsKey(a) || channels.containsKey("s:$a") || gatts.size >= MAX_LINKS) return
        val connectNow = theirs != null && theirs.size == EPH_ID_LEN && compare(advertId, theirs) < 0
        if (connectNow) {
            // Our rotating id is the lower one, so this side connects (one link per pair, not two).
            connect(dev)
            return
        }
        // Either the other phone connects to us, or the scan response hasn't arrived yet.
        // If no link to this phone exists after 6 seconds, connect ourselves.
        if (waiting.add(a)) io.schedule(Runnable {
            guarded("connect") {
                waiting.remove(a)
                if (!gatts.containsKey(a) && !channels.containsKey("s:$a") && !channels.containsKey("c:$a") && gatts.size < MAX_LINKS) {
                    connect(dev)
                }
            }
        }, 6, TimeUnit.SECONDS)
    }

    private fun connect(dev: BluetoothDevice) {
        onStatus("connecting to ${dev.address}")
        gatts[dev.address] = dev.connectGatt(context, false, gattCb, BluetoothDevice.TRANSPORT_LE)
    }

    private fun startDiscovery(g: BluetoothGatt) {
        if (discovering.add(g.device.address)) g.discoverServices()
    }

    // ---- we are the client ----
    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            guarded("gatt") {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    // HIGH asks Android for ~11.25 ms connection interval, the fastest public setting.
                    g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                    // Prefer the 2M PHY: roughly doubles throughput on phones that support it, 1M elsewhere.
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        try {
                            g.setPreferredPhy(
                                BluetoothDevice.PHY_LE_2M_MASK,
                                BluetoothDevice.PHY_LE_2M_MASK,
                                BluetoothDevice.PHY_OPTION_NO_PREFERRED,
                            )
                        } catch (_: Throwable) {
                        }
                    }
                    if (!g.requestMtu(WANT_MTU)) io.execute(Runnable { guarded("discover") { startDiscovery(g) } })
                    // don't wait forever for the MTU reply
                    io.schedule(Runnable { guarded("discover") { startDiscovery(g) } }, 3, TimeUnit.SECONDS)
                } else io.execute(Runnable { guarded("disconnect") { dropClient(g) } })
            }
        }

        override fun onPhyUpdate(g: BluetoothGatt, txPhy: Int, rxPhy: Int, status: Int) {
            guarded("gatt") {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    val label = when {
                        (txPhy and BluetoothDevice.PHY_LE_2M_MASK) != 0 -> "2M"
                        else -> "1M"
                    }
                    io.execute(Runnable {
                        guarded("gatt") {
                            val mtu = clientMtu[g.device.address]
                            onStatus(if (mtu != null) "radio ${label} phy, mtu $mtu" else "radio $label phy")
                        }
                    })
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            io.execute(Runnable {
                guarded("gatt") {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        clientMtu[g.device.address] = mtu
                        node.setFrameSize("c:${g.device.address}", frameFor(mtu))
                        onStatus("mtu $mtu \u00b7 ${frameFor(mtu)} bytes per packet")
                    }
                    startDiscovery(g)
                }
            })
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            guarded("gatt") {
                val c = g.getService(SERVICE)?.getCharacteristic(CHAR)
                val d = c?.getDescriptor(CCCD)
                if (c == null || d == null) {
                    g.disconnect()
                } else {
                    g.setCharacteristicNotification(c, true)
                    d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    g.writeDescriptor(d)
                }
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                guarded("gatt") { g.disconnect() }
                return
            }
            io.execute(Runnable {
                guarded("gatt") {
                    val c = g.getService(SERVICE)?.getCharacteristic(CHAR) ?: return@guarded
                    val id = "c:${g.device.address}"
                    channels[id] = Channel { f ->
                        c.value = f
                        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                        g.writeCharacteristic(c)
                    }
                    node.neighborUp(id, frameFor(clientMtu[g.device.address] ?: 23))
                    onStatus("connected to a phone")
                    onLinks(channels.size)
                    onLinkUp()
                }
            })
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            guarded("gatt") {
                val v = c.value ?: return@guarded
                framesIn.incrementAndGet()
                io.execute(Runnable { guarded("receive") { node.onFrame("c:${g.device.address}", v) } })
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            io.execute(Runnable { guarded("ble write") { channels["c:${g.device.address}"]?.done() } })
        }
    }

    private fun dropClient(g: BluetoothGatt) {
        val a = g.device.address
        val id = "c:$a"
        channels.remove(id)?.dead = true
        node.neighborDown(id)
        gatts.remove(a); clientMtu.remove(a); discovering.remove(a); rssi.remove(a)
        onLinks(channels.size)
        onStatus("a phone disconnected")
        g.close()
    }

    // ---- we are the server ----
    private val serverCb = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(d: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) return
            io.execute(Runnable {
                guarded("gatt server") {
                    val id = "s:${d.address}"
                    channels.remove(id)?.dead = true
                    node.neighborDown(id)
                    serverMtu.remove(d.address)
                    onLinks(channels.size)
                }
            })
        }

        override fun onMtuChanged(d: BluetoothDevice, mtu: Int) {
            io.execute(Runnable {
                guarded("gatt server") {
                    serverMtu[d.address] = mtu
                    node.setFrameSize("s:${d.address}", frameFor(mtu))
                }
            })
        }

        override fun onDescriptorWriteRequest(
            d: BluetoothDevice, requestId: Int, desc: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            guarded("gatt server") {
                if (responseNeeded) server?.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
            if (desc.uuid != CCCD) return
            io.execute(Runnable {
                guarded("gatt server") {
                    val id = "s:${d.address}"
                    val sc = serverChar ?: return@guarded
                    if (channels.containsKey(id)) return@guarded
                    channels[id] = Channel { f ->
                        sc.value = f
                        server?.notifyCharacteristicChanged(d, sc, false) ?: false
                    }
                    node.neighborUp(id, frameFor(serverMtu[d.address] ?: 23))
                    onStatus("a phone connected to us")
                    onLinks(channels.size)
                    onLinkUp()
                }
            })
        }

        override fun onCharacteristicWriteRequest(
            d: BluetoothDevice, requestId: Int, c: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            guarded("gatt server") {
                if (responseNeeded) server?.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                framesIn.incrementAndGet()
                io.execute(Runnable { guarded("receive") { node.onFrame("s:${d.address}", value) } })
            }
        }

        override fun onNotificationSent(d: BluetoothDevice, status: Int) {
            io.execute(Runnable { guarded("ble write") { channels["s:${d.address}"]?.done() } })
        }
    }
}
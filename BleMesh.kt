package com.example.meshchat

import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.os.ParcelUuid
import mesh.Node
import mesh.Packet
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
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
    private val myHash: ByteArray,
    private val onMessage: (Packet) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onLinkUp: () -> Unit = {},
    private val onLinks: (Int) -> Unit = {},
) {
    companion object {
        // Changing these makes older app versions invisible to this one, so mixed versions can't garble each other.
        val SERVICE: UUID = UUID.fromString("7d1c0a62-5f4e-4c3e-9a57-0b6f1c2e8d11")
        val CHAR: UUID = UUID.fromString("7d1c0a63-5f4e-4c3e-9a57-0b6f1c2e8d11")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val DEFAULT_FRAME = 20   // ATT default MTU (23) minus 3: the safe size before negotiation
        const val WANT_MTU = 247
        const val MAX_FRAME = 180
        const val MAX_LINKS = 6        // Android allows about 7 simultaneous BLE connections
        const val COMPANY = 0xFFFF     // manufacturer-data id we use to advertise our short id
        private const val TX_TIMEOUT_MS = 1500L
        private const val RETRY_DELAY_MS = 60L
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

    private val node = Node(
        myHash, DEFAULT_FRAME,
        Node.Link { peer, frame -> channels[peer]?.enqueue(frame) },
        Node.Inbox { p -> onMessage(p) },
    )

    fun diag(): String =
        "links ${channels.size} · frames out ${framesOut.get()} in ${framesIn.get()} · packets ok ${node.packetsOk} bad ${node.packetsBad}"

    private fun frameFor(mtu: Int) = (mtu - 3).coerceIn(DEFAULT_FRAME, MAX_FRAME)

    /**
     * BLE allows one operation in flight per connection, so frames wait in a queue.
     * Includes a timeout guard so a dropped callback on a device stack never permanently stalls later frames.
     */
    private inner class Channel(val write: (ByteArray) -> Boolean) {
        private val queue = ArrayDeque<ByteArray>()
        private var busy = false
        private var watchdog: ScheduledFuture<*>? = null
        var dead = false

        fun enqueue(f: ByteArray) {
            if (dead) return
            queue.addLast(f.copyOf())
            pump()
        }

        fun done() {
            if (dead) return
            watchdog?.cancel(false)
            watchdog = null
            busy = false
            pump()
        }

        fun close() {
            dead = true
            watchdog?.cancel(false)
            watchdog = null
            queue.clear()
            busy = false
        }

        private fun pump() {
            if (busy || dead) return
            val f = queue.firstOrNull() ?: return
            busy = true
            val started = try {
                write(f)
            } catch (_: Throwable) {
                false
            }
            if (started) {
                queue.removeFirst()
                framesOut.incrementAndGet()
                watchdog?.cancel(false)
                watchdog = io.schedule({
                    if (!dead && busy) {
                        busy = false
                        pump()
                    }
                }, TX_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } else {
                busy = false
                watchdog?.cancel(false)
                watchdog = null
                io.schedule({ pump() }, RETRY_DELAY_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    fun send(recipient: ByteArray, payload: ByteArray) = io.execute { node.send(recipient, payload) }

    fun start() {
        val a = adapter
        if (a == null || !a.isEnabled) {
            onStatus("Bluetooth is off")
            return
        }
        io.execute {
            server = manager.openGattServer(context, serverCb)
            val ch = BluetoothGattCharacteristic(
                CHAR,
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or
                    BluetoothGattCharacteristic.PROPERTY_WRITE or
                    BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_WRITE,
            )
            ch.addDescriptor(
                BluetoothGattDescriptor(
                    CCCD,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                ),
            )
            serverChar = ch
            val svc = BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            svc.addCharacteristic(ch)
            server?.addService(svc)
        }
        val adv = a.bluetoothLeAdvertiser
        if (adv == null) {
            onStatus("this phone can't advertise over BLE")
        } else {
            adv.startAdvertising(
                AdvertiseSettings.Builder()
                    .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                    .setConnectable(true)
                    .build(),
                AdvertiseData.Builder()
                    .setIncludeDeviceName(false)
                    .addServiceUuid(ParcelUuid(SERVICE))
                    .addManufacturerData(COMPANY, myHash)
                    .build(),
                advCb,
            )
        }
        a.bluetoothLeScanner?.startScan(
            listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(SERVICE)).build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
            scanCb,
        )
        onStatus("looking for nearby phones")
    }

    fun stop() {
        adapter?.bluetoothLeScanner?.stopScan(scanCb)
        adapter?.bluetoothLeAdvertiser?.stopAdvertising(advCb)
        io.execute {
            gatts.values.forEach { it.close() }
            gatts.clear()
            channels.values.forEach { it.close() }
            channels.clear()
            clientMtu.clear()
            serverMtu.clear()
            discovering.clear()
            waiting.clear()
            onLinks(0)
            server?.close()
            server = null
        }
    }

    // ---- advertising / scanning ----
    private val advCb = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) { onStatus("advertising failed ($errorCode)") }
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, r: ScanResult) {
            val d = r.device
            val theirs = r.scanRecord?.getManufacturerSpecificData(COMPANY)?.copyOf()
            io.execute { maybeConnect(d, theirs) }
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
        if (theirs != null && theirs.size == myHash.size) {
            val c = compare(myHash, theirs)
            if (c == 0) return
            if (c > 0) {
                if (waiting.add(a)) {
                    io.schedule({
                        waiting.remove(a)
                        if (!gatts.containsKey(a) && !channels.containsKey("s:$a") && !channels.containsKey("c:$a")) {
                            connect(dev)
                        }
                    }, 10, TimeUnit.SECONDS)
                }
                return
            }
        }
        connect(dev)
    }

    private fun connect(dev: BluetoothDevice) {
        if (gatts.containsKey(dev.address)) return
        onStatus("connecting to ${dev.address}")
        gatts[dev.address] = dev.connectGatt(context, false, gattCb, BluetoothDevice.TRANSPORT_LE)
    }

    private fun startDiscovery(g: BluetoothGatt) {
        val addr = g.device.address
        if (!gatts.containsKey(addr)) return
        if (discovering.add(addr)) {
            g.discoverServices()
        }
    }

    // ---- we are the client ----
    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                io.execute {
                    if (!g.requestMtu(WANT_MTU)) {
                        startDiscovery(g)
                    } else {
                        io.schedule({ startDiscovery(g) }, 1200, TimeUnit.MILLISECONDS)
                    }
                }
            } else {
                io.execute { dropClient(g) }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            io.execute {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    clientMtu[g.device.address] = mtu
                    val fs = frameFor(mtu)
                    node.setFrameSize("c:${g.device.address}", fs)
                    onStatus("link speed set: $fs bytes per packet")
                }
                startDiscovery(g)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                io.execute { dropClient(g) }
                return
            }
            val c = g.getService(SERVICE)?.getCharacteristic(CHAR)
            val d = c?.getDescriptor(CCCD)
            if (c == null || d == null) {
                io.execute { dropClient(g) }
                return
            }
            g.setCharacteristicNotification(c, true)
            d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            g.writeDescriptor(d)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                io.execute { dropClient(g) }
                return
            }
            io.execute {
                val c = g.getService(SERVICE)?.getCharacteristic(CHAR) ?: return@execute
                val id = "c:${g.device.address}"
                if (channels.containsKey(id)) return@execute
                channels[id] = Channel { f ->
                    c.value = f
                    c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    g.writeCharacteristic(c)
                }
                val fs = frameFor(clientMtu[g.device.address] ?: 23)
                node.neighborUp(id, fs)
                onStatus("connected to a phone ($fs B frame)")
                onLinks(channels.size)
                onLinkUp()
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val v = c.value?.copyOf() ?: return
            framesIn.incrementAndGet()
            io.execute { node.onFrame("c:${g.device.address}", v) }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            io.execute { channels["c:${g.device.address}"]?.done() }
        }
    }

    private fun dropClient(g: BluetoothGatt) {
        val a = g.device.address
        val id = "c:$a"
        channels.remove(id)?.close()
        node.neighborDown(id)
        gatts.remove(a)
        clientMtu.remove(a)
        discovering.remove(a)
        onLinks(channels.size)
        onStatus("a phone disconnected")
        try { g.close() } catch (_: Throwable) {}
    }

    // ---- we are the server ----
    private val serverCb = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(d: BluetoothDevice, status: Int, newState: Int) {
            if (newState != BluetoothProfile.STATE_CONNECTED) {
                io.execute {
                    val id = "s:${d.address}"
                    channels.remove(id)?.close()
                    node.neighborDown(id)
                    serverMtu.remove(d.address)
                    onLinks(channels.size)
                }
            }
        }

        override fun onMtuChanged(d: BluetoothDevice, mtu: Int) {
            io.execute {
                serverMtu[d.address] = mtu
                val fs = frameFor(mtu)
                node.setFrameSize("s:${d.address}", fs)
            }
        }

        override fun onDescriptorWriteRequest(
            d: BluetoothDevice, requestId: Int, desc: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            if (responseNeeded) {
                server?.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            }
            if (desc.uuid != CCCD) return
            io.execute {
                val id = "s:${d.address}"
                val sc = serverChar ?: return@execute
                if (channels.containsKey(id)) return@execute
                channels[id] = Channel { f ->
                    sc.value = f
                    server?.notifyCharacteristicChanged(d, sc, false) ?: false
                }
                val fs = frameFor(serverMtu[d.address] ?: 23)
                node.neighborUp(id, fs)
                onStatus("a phone connected to us ($fs B frame)")
                onLinks(channels.size)
                onLinkUp()
            }
        }

        override fun onCharacteristicWriteRequest(
            d: BluetoothDevice, requestId: Int, c: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            val copied = value.copyOf()
            if (responseNeeded) {
                server?.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset, copied)
            }
            framesIn.incrementAndGet()
            io.execute { node.onFrame("s:${d.address}", copied) }
        }

        override fun onNotificationSent(d: BluetoothDevice, status: Int) {
            io.execute { channels["s:${d.address}"]?.done() }
        }
    }
}
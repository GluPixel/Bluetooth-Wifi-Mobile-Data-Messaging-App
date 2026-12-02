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
import java.util.concurrent.TimeUnit

/**
 * Bluetooth LE transport for mesh.Node. Every phone is BOTH a GATT server (advertises, accepts writes,
 * sends notifications) and a GATT client (scans, connects). One connection carries frames both ways:
 * we write to the peer's characteristic, and the peer notifies us on it.
 * All Node/state access happens on the single `io` thread, because Node is not thread-safe.
 */
@SuppressLint("MissingPermission") // the Activity requests permissions before calling start()
@Suppress("DEPRECATION")           // old characteristic APIs work on every Android version we target
class BleMesh(
    private val context: Context,
    myHash: ByteArray,
    private val onMessage: (Packet) -> Unit,
    private val onStatus: (String) -> Unit,
    private val onLinkUp: () -> Unit = {},
) {
    companion object {
        val SERVICE: UUID = UUID.fromString("7d1c0a52-5f4e-4c3e-9a57-0b6f1c2e8d11")
        val CHAR: UUID = UUID.fromString("7d1c0a53-5f4e-4c3e-9a57-0b6f1c2e8d11")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val FRAME = 20     // default ATT MTU (23) minus 3 bytes of overhead; always safe, but slow
        const val MAX_LINKS = 6  // Android allows about 7 simultaneous BLE connections
    }

    private val io = Executors.newSingleThreadScheduledExecutor()
    private val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val adapter: BluetoothAdapter? = manager.adapter

    private var server: BluetoothGattServer? = null
    private var serverChar: BluetoothGattCharacteristic? = null
    private val gatts = HashMap<String, BluetoothGatt>()   // our outgoing connections, by address
    private val channels = HashMap<String, Channel>()      // "c:addr" (we are client) or "s:addr" (we are server)

    private val node = Node(
        myHash, FRAME,
        Node.Link { peer, frame -> channels[peer]?.enqueue(frame) },
        Node.Inbox { p -> onMessage(p) },
    )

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
            if (write(f)) queue.removeFirst()
            else { busy = false; io.schedule({ pump() }, 50, TimeUnit.MILLISECONDS) } // stack busy: retry
        }
    }

    fun send(recipient: ByteArray, payload: ByteArray) = io.execute { node.send(recipient, payload) }

    fun start() {
        val a = adapter
        if (a == null || !a.isEnabled) { onStatus("Bluetooth is off"); return }
        io.execute {
            val opened = manager.openGattServer(context, serverCb)
            if (opened == null) { onStatus("couldn't open the Bluetooth GATT server"); return@execute }
            server = opened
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
            if (server?.addService(svc) != true) onStatus("couldn't register the MeshChat Bluetooth service")
        }
    }

    /** Start advertising only after Android confirms the GATT service is registered. */
    private fun startRadio() {
        val a = adapter ?: return
        val adv = a.bluetoothLeAdvertiser
        if (adv == null) onStatus("this phone can't advertise over BLE") else adv.startAdvertising(
            AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
                .setConnectable(true).build(),
            AdvertiseData.Builder().setIncludeDeviceName(false).addServiceUuid(ParcelUuid(SERVICE)).build(),
            advCb,
        )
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
            gatts.values.forEach { it.close() }; gatts.clear()
            channels.values.forEach { it.dead = true }; channels.clear()
            server?.close(); server = null
        }
    }

    // ---- advertising / scanning ----
    private val advCb = object : AdvertiseCallback() {
        override fun onStartFailure(errorCode: Int) { onStatus("advertising failed ($errorCode)") }
    }
    private val scanCb = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, r: ScanResult) { val d = r.device; io.execute { maybeConnect(d) } }
    }
    private fun maybeConnect(dev: BluetoothDevice) {
        val a = dev.address
        // skip phones we're already connected to, including ones that connected to us first
        if (gatts.containsKey(a) || channels.containsKey("s:$a") || gatts.size >= MAX_LINKS) return
        gatts[a] = dev.connectGatt(context, false, gattCb, BluetoothDevice.TRANSPORT_LE)
    }

    // ---- we are the client ----
    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) g.discoverServices()
            else io.execute { dropClient(g) }
        }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) { g.disconnect(); return }
            val c = g.getService(SERVICE)?.getCharacteristic(CHAR)
            val d = c?.getDescriptor(CCCD)
            if (c == null || d == null) { g.disconnect(); return }
            g.setCharacteristicNotification(c, true)
            d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            g.writeDescriptor(d)
        }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) { g.disconnect(); return }
            io.execute {
                val c = g.getService(SERVICE)?.getCharacteristic(CHAR) ?: return@execute
                val id = "c:${g.device.address}"
                channels[id] = Channel { f ->
                    c.value = f
                    c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    g.writeCharacteristic(c)
                }
                node.neighborUp(id)
                onStatus("connected to a phone ($id)")
                onLinkUp()
            }
        }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val v = c.value ?: return
            io.execute { node.onFrame("c:${g.device.address}", v) }
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            io.execute { channels["c:${g.device.address}"]?.done() }
        }
    }
    private fun dropClient(g: BluetoothGatt) {
        val id = "c:${g.device.address}"
        channels.remove(id)?.dead = true
        node.neighborDown(id)
        gatts.remove(g.device.address)
        g.close()
    }

    // ---- we are the server ----
    private val serverCb = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (status == BluetoothGatt.GATT_SUCCESS) startRadio() else onStatus("GATT service registration failed ($status)")
        }
        override fun onConnectionStateChange(d: BluetoothDevice, status: Int, newState: Int) {
            if (newState != BluetoothProfile.STATE_CONNECTED) io.execute {
                val id = "s:${d.address}"
                channels.remove(id)?.dead = true
                node.neighborDown(id)
            }
        }
        override fun onDescriptorWriteRequest(
            d: BluetoothDevice, requestId: Int, desc: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            desc.value = value
            if (responseNeeded) server?.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            if (desc.uuid != CCCD || !value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) return
            io.execute {
                val id = "s:${d.address}"
                val sc = serverChar ?: return@execute
                if (channels.containsKey(id)) return@execute
                channels[id] = Channel { f ->
                    sc.value = f
                    server?.notifyCharacteristicChanged(d, sc, false) ?: false
                }
                node.neighborUp(id)
                onStatus("a phone connected to us ($id)")
                onLinkUp()
            }
        }
        override fun onCharacteristicWriteRequest(
            d: BluetoothDevice, requestId: Int, c: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            if (responseNeeded) server?.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
            io.execute { node.onFrame("s:${d.address}", value) }
        }
        override fun onNotificationSent(d: BluetoothDevice, status: Int) {
            io.execute { channels["s:${d.address}"]?.done() }
        }
    }
}

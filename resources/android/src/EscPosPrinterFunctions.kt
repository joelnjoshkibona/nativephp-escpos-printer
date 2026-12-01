package com.blutrixx.plugins.escposprinter

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.util.Base64
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.dantsu.escposprinter.EscPosPrinter
import com.dantsu.escposprinter.connection.bluetooth.BluetoothConnection
import com.dantsu.escposprinter.textparser.PrinterTextParserImg
import com.nativephp.mobile.bridge.BridgeFunction

/**
 * Bluetooth ESC/POS thermal printers (58 mm, 203 dpi, 32 characters a line), through DantSu's ESCPOS-ThermalPrinter.
 * Callable from PHP (the facade) or straight from a web view (POST /_native/api/call). One printer connection is kept
 * for the app's life.
 *
 * Setting a printer up from inside the app: Status, EnableBluetooth (Android's own "turn on Bluetooth?" question),
 * Scan + Found (the Bluetooth devices nearby that say a name, as Android's own "Pair new device" lists them; likely
 * printers sorted first),
 * Pair (Android asks the PIN when the device has one) + BondState (how pairing went), Connect.
 * Permissions: Android 12 and later ask "nearby devices" (BLUETOOTH_CONNECT, BLUETOOTH_SCAN with neverForLocation, so no
 * location); older versions grant BLUETOOTH / BLUETOOTH_ADMIN at install and need location only to search.
 *
 * v2: errors are short fixed codes, never sentences or data from the print: permission, no-bluetooth, bluetooth-off,
 * no-printer, not-connected, print-failed, nothing-to-print, no-logo, scan-failed, pair-failed. An app translates them.
 */
object EscPosPrinterFunctions {

    private const val TAG = "EscPosPrinter"
    private const val REQUEST_CODE = 4710

    private var printer: EscPosPrinter? = null
    private var bluetoothConnection: BluetoothConnection? = null
    private var deviceName: String? = null

    private const val PRINTER_DPI = 203
    private const val PRINTER_WIDTH_MM = 48f
    private const val PRINTER_CHARS_PER_LINE = 32

    /** To use paired printers: BLUETOOTH_CONNECT on Android 12+, nothing before (BLUETOOTH is granted at install). */
    private fun needed(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) listOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyList()

    /** To search for printers nearby: BLUETOOTH_SCAN on Android 12+, location before. */
    private fun neededToScan(): List<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) listOf(Manifest.permission.BLUETOOTH_SCAN) else listOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun granted(context: Context, permissions: List<String>): Boolean =
        permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

    private fun hasPermissions(context: Context): Boolean = granted(context, needed())

    private fun adapter(context: Context): BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    /** The paired devices, or an error word: "permission", "no-bluetooth", "bluetooth-off". */
    private fun bonded(context: Context): kotlin.Pair<List<BluetoothDevice>, String?> {
        if (!hasPermissions(context)) return kotlin.Pair(emptyList(), "permission")
        val adapter = adapter(context) ?: return kotlin.Pair(emptyList(), "no-bluetooth")
        if (!adapter.isEnabled) return kotlin.Pair(emptyList(), "bluetooth-off")
        return try {
            kotlin.Pair(adapter.bondedDevices?.toList() ?: emptyList(), null)
        } catch (e: SecurityException) {
            kotlin.Pair(emptyList(), "permission")
        }
    }

    private fun label(device: BluetoothDevice): String =
        try { device.name ?: device.address } catch (e: SecurityException) { device.address }

    /** { granted } to use paired printers, { scan } to search for new ones. */
    class CheckPermissions(private val context: Context) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> =
            mapOf("granted" to hasPermissions(context), "scan" to granted(context, neededToScan()))
    }

    /** Asks Android for whatever is missing of both (one question on Android 12+: "nearby devices"). */
    class RequestPermissions(private val activity: FragmentActivity) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val missing = (needed() + neededToScan()).filter { ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED }
            if (missing.isEmpty()) return mapOf("granted" to true, "asked" to false)
            activity.runOnUiThread { ActivityCompat.requestPermissions(activity, missing.toTypedArray(), REQUEST_CODE) }
            return mapOf("granted" to false, "asked" to true)
        }
    }

    /** Where setting up stands: { bluetooth: on|off|none, granted, scan, connected, device }. */
    class Status(private val context: Context) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val adapter = adapter(context)
            val bluetooth = when {
                adapter == null -> "none"
                adapter.isEnabled -> "on"
                else -> "off"
            }
            val connected = printer != null && bluetoothConnection?.isConnected == true
            return mapOf(
                "bluetooth" to bluetooth,
                "granted" to hasPermissions(context),
                "scan" to granted(context, neededToScan()),
                "connected" to connected,
                "device" to (if (connected) deviceName ?: "" else ""),
            )
        }
    }

    /** Shows Android's own "turn on Bluetooth?" question: { enabled: true } when it is on already, else { asked }. */
    class EnableBluetooth(private val activity: FragmentActivity) : BridgeFunction {
        @SuppressLint("MissingPermission")
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val adapter = adapter(activity) ?: return mapOf("error" to "no-bluetooth")
            if (adapter.isEnabled) return mapOf("enabled" to true)
            if (!hasPermissions(activity)) return mapOf("error" to "permission")
            return try {
                activity.runOnUiThread {
                    try {
                        activity.startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                    } catch (e: Exception) {
                        Log.w(TAG, "enable question failed: ${e.javaClass.simpleName}")
                    }
                }
                mapOf("enabled" to false, "asked" to true)
            } catch (e: SecurityException) {
                mapOf("error" to "permission")
            }
        }
    }

    /* ---------------------------------------------------------------- searching and pairing (from DevBiz D212) */

    private class Seen(val name: String, val address: String, val likely: Boolean, val kind: String)

    /** Devices of the current search (paired ones first, then each one heard), in that order; read by Found. */
    private val seen = LinkedHashMap<String, Seen>()
    /** Addresses whose last pairing went from "pairing" back to "not paired" (refused, wrong PIN, timed out). */
    private val pairFailed = HashSet<String>()
    private var listener: BroadcastReceiver? = null
    private val main = Handler(Looper.getMainLooper())
    private const val SEARCH_SECONDS = 20L
    /** When the current search window ends (0: none): discovery that Android ends sooner is started again until then. */
    @Volatile private var searchUntil = 0L
    private val PRINTER_NAME = Regex("print|pos|rpp|mtp|pt-?\\d|thermal|receipt|m1k|zj-|gp-|xp-|bt-?p", RegexOption.IGNORE_CASE)

    /** A printer says so in its class, or in the name most cheap 58 mm ones carry. Only used to list likely ones first. */
    @SuppressLint("MissingPermission")
    private fun looksLikePrinter(device: BluetoothDevice, name: String): Boolean {
        val major = try { device.bluetoothClass?.majorDeviceClass } catch (e: SecurityException) { null }
        return major == BluetoothClass.Device.Major.IMAGING || (name.isNotEmpty() && PRINTER_NAME.containsMatchIn(name))
    }

    /** classic | le (low energy) | dual | unknown */
    private fun kindOf(device: BluetoothDevice): String = try {
        when (device.type) {
            BluetoothDevice.DEVICE_TYPE_CLASSIC -> "classic"
            BluetoothDevice.DEVICE_TYPE_LE -> "le"
            BluetoothDevice.DEVICE_TYPE_DUAL -> "dual"
            else -> "unknown"
        }
    } catch (e: SecurityException) { "unknown" }

    /** Notes a device; a name heard now (or before) is kept, as many devices only say it after the first sighting. */
    @SuppressLint("MissingPermission")
    private fun remember(device: BluetoothDevice, heardName: String? = null) {
        val own = try { device.name } catch (e: SecurityException) { null }
        synchronized(seen) {
            val name = heardName?.takeIf { it.isNotBlank() } ?: own?.takeIf { it.isNotBlank() } ?: seen[device.address]?.name.orEmpty()
            seen[device.address] = Seen(name, device.address, looksLikePrinter(device, name), kindOf(device))
        }
    }

    @Suppress("DEPRECATION")
    private fun deviceOf(intent: Intent): BluetoothDevice? = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)

    /** Classic discovery: found, a name that came later, and how pairing went. */
    private fun listen(context: Context) {
        if (listener != null) return
        val app = context.applicationContext
        listener = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action == BluetoothAdapter.ACTION_DISCOVERY_FINISHED) return discoveryEnded(c)
                if (intent.action == BluetoothAdapter.ACTION_DISCOVERY_STARTED) return Log.d(TAG, "discovery started").let {}
                val device = deviceOf(intent) ?: return
                when (intent.action) {
                    BluetoothDevice.ACTION_FOUND, BluetoothDevice.ACTION_NAME_CHANGED -> {
                        remember(device, intent.getStringExtra(BluetoothDevice.EXTRA_NAME))
                        Log.d(TAG, "heard ${intent.action?.substringAfterLast('.')} (${synchronized(seen) { seen.size }} so far)")
                    }
                    BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                        val now = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
                        val before = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)
                        synchronized(pairFailed) {
                            if (now == BluetoothDevice.BOND_NONE && before == BluetoothDevice.BOND_BONDING) pairFailed.add(device.address)
                            if (now == BluetoothDevice.BOND_BONDED) pairFailed.remove(device.address)
                        }
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothDevice.ACTION_NAME_CHANGED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        // EXPORTED: Bluetooth's broadcasts come from the Bluetooth app (its own uid), not from "android", so a NOT_EXPORTED
        // receiver never hears them on some devices (a Telpo M1K on Android 12 heard nothing). They are protected
        // broadcasts: only the system can send them, so exporting lets no other app in.
        ContextCompat.registerReceiver(app, listener, filter, ContextCompat.RECEIVER_EXPORTED)
    }

    @SuppressLint("MissingPermission")
    private fun stopSearch(adapter: BluetoothAdapter?) {
        searchUntil = 0L
        try { adapter?.takeIf { it.isDiscovering }?.cancelDiscovery() } catch (_: SecurityException) {}
    }

    /** Starts Android's discovery; one already running (Android's own Bluetooth screen, an earlier search) is cancelled first and given time to end, or the cancel lands after the start and ends it. */
    @SuppressLint("MissingPermission")
    private fun discover(adapter: BluetoothAdapter) {
        try {
            if (adapter.isDiscovering) {
                adapter.cancelDiscovery()
                main.postDelayed({ discover(adapter) }, 700)
                Log.d(TAG, "a search was running: cancelled, starting again shortly")
                return
            }
            Log.d(TAG, "discovery start: ${adapter.startDiscovery()}")
        } catch (e: SecurityException) {
            Log.w(TAG, "discovery refused: permission")
        }
    }

    /** Android ended discovery (each run lasts about 12 seconds): within the search window it starts again. */
    private fun discoveryEnded(context: Context) {
        val left = searchUntil - System.currentTimeMillis()
        Log.d(TAG, "discovery finished (${synchronized(seen) { seen.size }} heard), ${if (left > 0) "starting again" else "search over"}")
        if (left > 1500) adapter(context)?.let { a -> main.postDelayed({ if (searchUntil > System.currentTimeMillis()) discover(a) }, 300) }
    }

    /** none | bonding | bonded | failed (the last pairing was refused or timed out) */
    private fun bondOf(adapter: BluetoothAdapter, address: String): String = try {
        when (adapter.getRemoteDevice(address).bondState) {
            BluetoothDevice.BOND_BONDED -> "bonded"
            BluetoothDevice.BOND_BONDING -> "bonding"
            else -> if (synchronized(pairFailed) { address in pairFailed }) "failed" else "none"
        }
    } catch (e: IllegalArgumentException) { "none" }

    /**
     * Starts a search (it stops by itself after 20 seconds); the paired devices are listed straight away. { started } | { error }
     * Android's discovery, as its own Bluetooth screen uses: it finds classic devices and low-energy ones that say a name.
     * A separate low-energy scan was tried and dropped: it flooded the list with nameless beacons and phones (their
     * addresses change) and starved the classic search printers answer on.
     */
    class Scan(private val context: Context) : BridgeFunction {
        @SuppressLint("MissingPermission")
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val adapter = adapter(context) ?: return mapOf("error" to "no-bluetooth")
            if (!adapter.isEnabled) return mapOf("error" to "bluetooth-off")
            if (!hasPermissions(context) || !granted(context, neededToScan())) return mapOf("error" to "permission")
            return try {
                listen(context)
                synchronized(seen) { seen.clear() }
                adapter.bondedDevices?.forEach { remember(it) }
                main.removeCallbacksAndMessages(null)
                searchUntil = System.currentTimeMillis() + SEARCH_SECONDS * 1000
                discover(adapter)
                main.postDelayed({ stopSearch(adapter) }, SEARCH_SECONDS * 1000)
                mapOf("started" to true)
            } catch (e: SecurityException) {
                mapOf("error" to "permission")
            }
        }
    }

    /**
     * What the search has so far: { scanning, devices: [{ name, address, bond: none|bonding|bonded|failed, likely, kind }] },
     * likely printers first. Devices that never said a name are left out, as Android's own list does ({ unnamed: true } keeps them).
     */
    class Found(private val context: Context) : BridgeFunction {
        @SuppressLint("MissingPermission")
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val adapter = adapter(context) ?: return mapOf("scanning" to false, "devices" to emptyList<Any>())
            return try {
                val unnamed = parameters["unnamed"] == true
                val heard = synchronized(seen) { seen.values.toList() }.filter { unnamed || it.name.isNotBlank() }
                val devices = heard.map {
                    mapOf("name" to it.name, "address" to it.address, "bond" to bondOf(adapter, it.address), "likely" to it.likely, "kind" to it.kind)
                }.sortedWith(
                    compareByDescending<Map<String, Any>> { it["likely"] as Boolean }
                        .thenByDescending { it["bond"] == "bonded" }
                        .thenByDescending { (it["name"] as String).isNotEmpty() }
                )
                mapOf("scanning" to (adapter.isDiscovering || searchUntil > System.currentTimeMillis()), "devices" to devices)
            } catch (e: SecurityException) {
                mapOf("scanning" to false, "devices" to emptyList<Any>())
            }
        }
    }

    class StopScan(private val context: Context) : BridgeFunction {
        @SuppressLint("MissingPermission")
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            stopSearch(adapter(context))
            return mapOf("stopped" to true)
        }
    }

    /** Asks Android to pair with { address } (Android shows its own PIN or confirm question when the printer needs one). { bond } | { error } */
    class Pair(private val context: Context) : BridgeFunction {
        @SuppressLint("MissingPermission")
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val address = (parameters["address"] as? String)?.trim().orEmpty()
            if (!BluetoothAdapter.checkBluetoothAddress(address)) return mapOf("error" to "pair-failed")
            val adapter = adapter(context) ?: return mapOf("error" to "no-bluetooth")
            if (!adapter.isEnabled) return mapOf("error" to "bluetooth-off")
            if (!hasPermissions(context)) return mapOf("error" to "permission")
            return try {
                val device = adapter.getRemoteDevice(address)
                if (device.bondState == BluetoothDevice.BOND_BONDED) return mapOf("bond" to "bonded")
                listen(context) // to hear how the pairing goes (BondState)
                synchronized(pairFailed) { pairFailed.remove(address) }
                stopSearch(adapter) // pairing is slow and unreliable while searching
                if (device.bondState != BluetoothDevice.BOND_BONDING && !device.createBond()) return mapOf("error" to "pair-failed")
                mapOf("bond" to "bonding")
            } catch (e: SecurityException) {
                mapOf("error" to "permission")
            } catch (e: IllegalArgumentException) {
                mapOf("error" to "pair-failed")
            }
        }
    }

    /** How pairing with { address } stands: { bond: none|bonding|bonded|failed } | { error }. Poll it after Pair. */
    class BondState(private val context: Context) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val address = (parameters["address"] as? String)?.trim().orEmpty()
            if (!BluetoothAdapter.checkBluetoothAddress(address)) return mapOf("error" to "pair-failed")
            val adapter = adapter(context) ?: return mapOf("error" to "no-bluetooth")
            if (!hasPermissions(context)) return mapOf("error" to "permission")
            return try { mapOf("bond" to bondOf(adapter, address)) } catch (e: SecurityException) { mapOf("error" to "permission") }
        }
    }

    class Connect(private val context: Context) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val (devices, error) = bonded(context)
            if (error != null) return mapOf("error" to error)
            val wanted = (parameters["address"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            // a device asked for by address is tried even when it is not paired: some printers built into terminals
            // (Telpo) never finish pairing but take a connection
            val unpaired = wanted?.takeIf { w -> devices.none { it.address == w } && BluetoothAdapter.checkBluetoothAddress(w) }
                ?.let { w -> try { adapter(context)?.getRemoteDevice(w) } catch (e: IllegalArgumentException) { null } }
            val candidates = if (wanted != null) devices.filter { it.address == wanted } + listOfNotNull(unpaired) else devices
            if (candidates.isEmpty()) return mapOf("error" to "no-printer")

            for (device in candidates) {
                try {
                    val connection = BluetoothConnection(device).connect()
                    bluetoothConnection = connection
                    printer = EscPosPrinter(connection, PRINTER_DPI, PRINTER_WIDTH_MM, PRINTER_CHARS_PER_LINE)
                    deviceName = label(device)
                    Log.d(TAG, "connected")
                    return mapOf("device" to deviceName!!, "address" to device.address)
                } catch (e: Exception) {
                    Log.w(TAG, "a paired device did not answer: ${e.javaClass.simpleName}")
                }
            }
            bluetoothConnection = null
            printer = null
            deviceName = null
            return mapOf("error" to "no-printer")
        }
    }

    class Disconnect(private val context: Context) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            try { bluetoothConnection?.disconnect() } catch (e: Exception) { /* closed already */ }
            printer = null
            bluetoothConnection = null
            deviceName = null
            return mapOf("disconnected" to true)
        }
    }

    class IsConnected(private val context: Context) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val connected = printer != null && bluetoothConnection?.isConnected == true
            return mapOf("connected" to connected, "device" to (if (connected) deviceName ?: "" else ""))
        }
    }

    class GetPrinters(private val context: Context) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val (devices, error) = bonded(context)
            if (error != null) return mapOf("error" to error, "printers" to emptyList<Map<String, String>>())
            return mapOf("printers" to devices.map { mapOf("name" to label(it), "address" to it.address) })
        }
    }

    class Print(private val context: Context) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val commands = parameters["commands"] as? String ?: return mapOf("error" to "nothing-to-print")
            val current = printer ?: return mapOf("error" to "not-connected")
            return try {
                current.printFormattedText("[L]\n[L]\n$commands[L]\n[L]\n")
                mapOf("printed" to true)
            } catch (e: Exception) {
                Log.e(TAG, "print failed: ${e.javaClass.simpleName}")
                mapOf("error" to "print-failed")
            }
        }
    }

    class TestPrint(private val context: Context) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val current = printer ?: return mapOf("error" to "not-connected")
            val title = (parameters["title"] as? String)?.takeIf { it.isNotBlank() }?.take(32) ?: "ESC/POS printer"
            val text = "[C]<b>TEST PRINT</b>\n[C]================================\n[L]$title\n[L]${java.util.Date()}\n[C]================================\n"
            return try {
                current.printFormattedText("[L]\n[L]\n$text[L]\n[L]\n")
                mapOf("printed" to true)
            } catch (e: Exception) {
                Log.e(TAG, "test print failed: ${e.javaClass.simpleName}")
                mapOf("error" to "print-failed")
            }
        }
    }

    /**
     * The printer's hex picture of a logo, for an <img> line: { image } (the image itself, base64 PNG or JPEG, so an app
     * can keep its logo in its own code) or { filename } (a file in the app's Android assets/images/). No default logo.
     */
    class ConvertLogo(private val context: Context) : BridgeFunction {
        override fun execute(parameters: Map<String, Any>): Map<String, Any> {
            val current = printer ?: return mapOf("error" to "not-connected")
            val image = (parameters["image"] as? String)?.substringAfter("base64,")?.takeIf { it.isNotBlank() }
            val filename = (parameters["filename"] as? String)?.takeIf { it.matches(Regex("[A-Za-z0-9._-]+")) }
            return try {
                val bitmap = when {
                    image != null -> Base64.decode(image, Base64.DEFAULT).let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                    filename != null && context.assets.list("images")?.contains(filename) == true ->
                        context.assets.open("images/$filename").use { BitmapFactory.decodeStream(it) }
                    else -> null
                } ?: return mapOf("error" to "no-logo")
                val hex = PrinterTextParserImg.bitmapToHexadecimalString(current, bitmap)
                if (hex.isNullOrEmpty()) mapOf("error" to "no-logo") else mapOf("hex" to hex)
            } catch (e: Exception) {
                Log.e(TAG, "logo failed: ${e.javaClass.simpleName}")
                mapOf("error" to "no-logo")
            }
        }
    }
}

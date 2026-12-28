package com.example.fat32formatter

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.fat32formatter.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var usbManager: UsbManager
    private var selectedDevice: UsbDevice? = null
    private var isFormatting = false

    private val clusterOptions = listOf(
        "4 KB (8 sectors/cluster)" to 8,
        "8 KB (16 sectors/cluster)" to 16,
        "16 KB (32 sectors/cluster)" to 32,
        "32 KB (64 sectors/cluster - recommended >32 GB)" to 64
    )

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val device = getUsbDeviceExtra(intent)
                    if (granted && device != null) {
                        selectedDevice = device
                        onPermissionGranted(device)
                    } else {
                        appendLog("USB permission denied by user.")
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED,
                UsbManager.ACTION_USB_DEVICE_DETACHED -> scanDevices()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        binding.clusterSizeSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            clusterOptions.map { it.first }
        )
        binding.clusterSizeSpinner.setSelection(3) // 32 KB default

        binding.scanButton.setOnClickListener { scanDevices() }
        binding.formatButton.setOnClickListener { confirmAndStartFormat() }

        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(
            this,
            usbReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        scanDevices()
    }

    override fun onDestroy() {
        unregisterReceiver(usbReceiver)
        super.onDestroy()
    }

    private fun scanDevices() {
        val device = usbManager.deviceList.values.firstOrNull {
            UsbMassStorageDriver.isMassStorage(it)
        }
        selectedDevice = device
        if (device == null) {
            binding.deviceStatusText.text = "No USB Mass Storage device detected."
            binding.formatButton.isEnabled = false
        } else {
            val name = device.productName ?: "USB Storage Device"
            val vidPid = String.format(Locale.US, "%04X:%04X", device.vendorId, device.productId)
            binding.deviceStatusText.text = "Detected: $name ($vidPid)"
            binding.formatButton.isEnabled = !isFormatting
        }
    }

    private fun confirmAndStartFormat() {
        val device = selectedDevice ?: return
        val label = binding.volumeLabelInput.text?.toString().orEmpty().ifBlank { "SDCARD" }
        val clusterLabel = clusterOptions[binding.clusterSizeSpinner.selectedItemPosition].first

        AlertDialog.Builder(this)
            .setTitle("Erase & Format to FAT32?")
            .setMessage(
                "ALL DATA on ${device.productName ?: "the connected USB SD card"} will be permanently erased.

" +
                    "Volume Label: ${label.uppercase()}
Cluster Size: $clusterLabel"
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Format") { _, _ -> requestPermissionOrFormat(device) }
            .show()
    }

    private fun requestPermissionOrFormat(device: UsbDevice) {
        if (usbManager.hasPermission(device)) {
            onPermissionGranted(device)
        } else {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
            val pendingIntent = PendingIntent.getBroadcast(this, 0, intent, flags)
            usbManager.requestPermission(device, pendingIntent)
        }
    }

    private fun onPermissionGranted(device: UsbDevice) {
        if (isFormatting) return
        isFormatting = true
        binding.formatButton.isEnabled = false
        binding.scanButton.isEnabled = false
        binding.progressBar.visibility = View.VISIBLE
        binding.progressBar.progress = 0
        binding.logText.text = ""

        val label = binding.volumeLabelInput.text?.toString().orEmpty()
        val sectorsPerCluster = clusterOptions[binding.clusterSizeSpinner.selectedItemPosition].second

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                UsbMassStorageDriver(usbManager, device).use { driver ->
                    driver.open()
                    driver.testUnitReady()
                    val capacity = driver.readCapacity()
                    val sizeGb = capacity.totalBytes / (1024.0 * 1024.0 * 1024.0)
                    withContext(Dispatchers.Main) {
                        appendLog(
                            String.format(
                                Locale.US,
                                "Card capacity: %.2f GB (%d sectors)",
                                sizeGb,
                                capacity.sectorCount
                            )
                        )
                    }

                    Fat32Formatter.format(
                        driver = driver,
                        totalSectors = capacity.sectorCount,
                        rawLabel = label,
                        sectorsPerCluster = sectorsPerCluster
                    ) { percent, msg ->
                        runOnUiThread {
                            binding.progressBar.progress = percent
                            appendLog(msg)
                        }
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    appendLog("ERROR: ${e.message ?: e.javaClass.simpleName}")
                }
            } finally {
                withContext(Dispatchers.Main) {
                    isFormatting = false
                    binding.scanButton.isEnabled = true
                    binding.formatButton.isEnabled = selectedDevice != null
                }
            }
        }
    }

    private fun appendLog(line: String) {
        val current = binding.logText.text?.toString().orEmpty()
        binding.logText.text = if (current.isEmpty()) line else "$current
$line"
    }

    private fun getUsbDeviceExtra(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }

    companion object {
        private const val ACTION_USB_PERMISSION = "com.example.fat32formatter.USB_PERMISSION"
    }
}

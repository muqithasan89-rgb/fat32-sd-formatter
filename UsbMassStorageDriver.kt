package com.example.fat32formatter

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal USB Mass Storage Bulk-Only Transport (BOT) driver using SCSI commands.
 * Allows raw sector reads/writes to an SD card attached via a USB OTG card reader
 * without requiring root access.
 */
class UsbMassStorageDriver(
    private val usbManager: UsbManager,
    val device: UsbDevice
) : AutoCloseable {

    data class Capacity(val sectorCount: Long, val sectorSize: Int) {
        val totalBytes: Long get() = sectorCount * sectorSize
    }

    private var connection: UsbDeviceConnection? = null
    private var usbInterface: UsbInterface? = null
    private var inEndpoint: UsbEndpoint? = null
    private var outEndpoint: UsbEndpoint? = null
    private var tagCounter = 1

    fun open() {
        val iface = findMassStorageInterface(device)
            ?: throw IOException("No USB Mass Storage (SCSI/BOT) interface found on this device.")

        var epIn: UsbEndpoint? = null
        var epOut: UsbEndpoint? = null
        for (i in 0 until iface.endpointCount) {
            val ep = iface.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) {
                    epIn = ep
                } else {
                    epOut = ep
                }
            }
        }
        if (epIn == null || epOut == null) {
            throw IOException("Missing bulk IN or OUT endpoint on USB Mass Storage interface.")
        }

        val conn = usbManager.openDevice(device)
            ?: throw IOException("Could not open USB device. Permission may have been denied.")

        if (!conn.claimInterface(iface, true)) {
            conn.close()
            throw IOException("Could not claim USB Mass Storage interface.")
        }

        connection = conn
        usbInterface = iface
        inEndpoint = epIn
        outEndpoint = epOut
    }

    fun testUnitReady(lun: Byte = 0) {
        val cdb = ByteArray(6) // 0x00 TEST UNIT READY
        sendCommand(cdb, lun, null, isRead = true)
    }

    fun readCapacity(lun: Byte = 0): Capacity {
        val cdb = ByteArray(10)
        cdb[0] = 0x25.toByte() // READ CAPACITY (10)
        val data = ByteArray(8)
        sendCommand(cdb, lun, data, isRead = true)

        val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        val lastLba = buf.int.toLong() and 0xFFFFFFFFL
        val blockSize = buf.int
        if (blockSize != 512) {
            throw IOException("Unsupported sector size: $blockSize bytes (only 512-byte sectors are supported).")
        }
        return Capacity(sectorCount = lastLba + 1L, sectorSize = blockSize)
    }

    fun writeSectors(lba: Long, data: ByteArray, sectorSize: Int = 512, lun: Byte = 0) {
        require(data.size % sectorSize == 0) { "Buffer size must be a multiple of sector size." }
        val blockCount = data.size / sectorSize
        require(blockCount in 1..0xFFFF) { "Block count out of range for WRITE(10): $blockCount" }

        val cdb = ByteArray(10)
        val buf = ByteBuffer.wrap(cdb).order(ByteOrder.BIG_ENDIAN)
        buf.put(0x2A.toByte()) // WRITE (10)
        buf.put(0x00.toByte())
        buf.putInt(lba.toInt())
        buf.put(0x00.toByte())
        buf.putShort(blockCount.toShort())
        buf.put(0x00.toByte())

        sendCommand(cdb, lun, data, isRead = false)
    }

    private fun sendCommand(
        cdb: ByteArray,
        lun: Byte,
        data: ByteArray?,
        isRead: Boolean,
        timeoutMs: Int = 10_000
    ) {
        val conn = connection ?: throw IOException("USB connection is not open.")
        val epIn = inEndpoint ?: throw IOException("IN endpoint unavailable.")
        val epOut = outEndpoint ?: throw IOException("OUT endpoint unavailable.")

        val tag = tagCounter++
        val transferLen = data?.size ?: 0
        val cbw = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x43425355) // "USBC"
            putInt(tag)
            putInt(transferLen)
            put((if (isRead && transferLen > 0) 0x80 else 0x00).toByte())
            put(lun)
            put(cdb.size.toByte())
            put(cdb)
        }.array()

        val cbwSent = conn.bulkTransfer(epOut, cbw, cbw.size, timeoutMs)
        if (cbwSent != cbw.size) {
            throw IOException("Failed to send USB CBW (sent=$cbwSent).")
        }

        if (data != null && transferLen > 0) {
            val transferred = if (isRead) {
                conn.bulkTransfer(epIn, data, transferLen, timeoutMs)
            } else {
                conn.bulkTransfer(epOut, data, transferLen, timeoutMs)
            }
            if (transferred != transferLen) {
                throw IOException("Data transfer incomplete (expected=$transferLen, actual=$transferred).")
            }
        }

        val csw = ByteArray(13)
        val cswRead = conn.bulkTransfer(epIn, csw, csw.size, timeoutMs)
        if (cswRead != csw.size) {
            throw IOException("Failed to read USB CSW (read=$cswRead).")
        }

        val cswBuf = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN)
        val signature = cswBuf.int
        val returnedTag = cswBuf.int
        cswBuf.int // data residue
        val status = cswBuf.get().toInt() and 0xFF

        if (signature != 0x53425355) { // "USBS"
            throw IOException("Invalid USB CSW signature: 0x${signature.toString(16)}")
        }
        if (returnedTag != tag) {
            throw IOException("USB CSW tag mismatch (expected=$tag, got=$returnedTag)")
        }
        if (status != 0) {
            throw IOException("SCSI command 0x${(cdb[0].toInt() and 0xFF).toString(16)} failed with CSW status $status.")
        }
    }

    override fun close() {
        val conn = connection
        val iface = usbInterface
        if (conn != null && iface != null) {
            conn.releaseInterface(iface)
        }
        conn?.close()
        connection = null
        usbInterface = null
        inEndpoint = null
        outEndpoint = null
    }

    companion object {
        private const val SUBCLASS_SCSI = 6
        private const val PROTOCOL_BOT = 0x50

        fun findMassStorageInterface(device: UsbDevice): UsbInterface? {
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
                    iface.interfaceSubclass == SUBCLASS_SCSI &&
                    iface.interfaceProtocol == PROTOCOL_BOT
                ) {
                    return iface
                }
            }
            return null
        }

        fun isMassStorage(device: UsbDevice): Boolean = findMassStorageInterface(device) != null
    }
}

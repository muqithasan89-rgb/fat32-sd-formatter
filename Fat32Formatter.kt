package com.example.fat32formatter

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.random.Random

/**
 * Formats a 512-byte-sector block device via [UsbMassStorageDriver] with a single
 * MBR FAT32 (LBA, type 0x0C) partition aligned to 1 MiB (LBA 2048).
 */
object Fat32Formatter {

    private const val SECTOR_SIZE = 512
    private const val PARTITION_START_LBA = 2048L
    private const val RESERVED_SECTORS = 32
    private const val NUM_FATS = 2
    private const val ROOT_CLUSTER = 2
    private const val FSINFO_SECTOR = 1
    private const val BACKUP_BOOT_SECTOR = 6
    private const val CHUNK_SECTORS = 128 // 64 KiB write chunks

    fun recommendSectorsPerCluster(totalBytes: Long): Int {
        val gb = totalBytes / (1024L * 1024L * 1024L)
        return when {
            gb <= 8L -> 8   // 4 KiB
            gb <= 16L -> 16 // 8 KiB
            gb <= 32L -> 32 // 16 KiB
            else -> 64      // 32 KiB (works smoothly up to 2 TiB)
        }
    }

    fun format(
        driver: UsbMassStorageDriver,
        totalSectors: Long,
        rawLabel: String,
        sectorsPerCluster: Int,
        onProgress: (percent: Int, message: String) -> Unit
    ) {
        require(totalSectors > PARTITION_START_LBA + 131_072L) {
            "SD card is too small for FAT32 formatting."
        }
        require(sectorsPerCluster in setOf(1, 2, 4, 8, 16, 32, 64, 128)) {
            "Invalid sectorsPerCluster: $sectorsPerCluster"
        }

        val label = sanitizeLabel(rawLabel)
        val partitionSectors = totalSectors - PARTITION_START_LBA
        val sectorsPerFat = calculateFatSize(partitionSectors, sectorsPerCluster)
        val dataStartOffset = RESERVED_SECTORS.toLong() + NUM_FATS.toLong() * sectorsPerFat
        val totalClusters = (partitionSectors - dataStartOffset) / sectorsPerCluster

        if (totalClusters < 65_525L) {
            throw IllegalArgumentException(
                "Too few clusters ($totalClusters) for FAT32. Choose a smaller cluster size."
            )
        }

        val volumeSerial = Random.nextInt()

        onProgress(5, "Writing MBR partition table...")
        val mbr = buildMbr(PARTITION_START_LBA, partitionSectors)
        driver.writeSectors(0L, mbr)

        onProgress(15, "Writing FAT32 boot sector and FSInfo...")
        val vbr = buildBootSector(
            hiddenSectors = PARTITION_START_LBA,
            totalPartitionSectors = partitionSectors,
            sectorsPerCluster = sectorsPerCluster,
            sectorsPerFat = sectorsPerFat,
            volumeSerial = volumeSerial,
            label11 = label
        )
        val fsInfo = buildFsInfo(freeClusters = (totalClusters - 1L).coerceAtLeast(0L))

        driver.writeSectors(PARTITION_START_LBA, vbr)
        driver.writeSectors(PARTITION_START_LBA + FSINFO_SECTOR, fsInfo)
        driver.writeSectors(PARTITION_START_LBA + BACKUP_BOOT_SECTOR, vbr)
        driver.writeSectors(PARTITION_START_LBA + BACKUP_BOOT_SECTOR + FSINFO_SECTOR, fsInfo)

        // Zero out remaining reserved sectors before FAT1
        val zeroSector = ByteArray(SECTOR_SIZE)
        for (s in 2 until RESERVED_SECTORS) {
            if (s == BACKUP_BOOT_SECTOR || s == BACKUP_BOOT_SECTOR + FSINFO_SECTOR) continue
            driver.writeSectors(PARTITION_START_LBA + s, zeroSector)
        }

        // Write FAT1 and FAT2
        val zeroChunk = ByteArray(CHUNK_SECTORS * SECTOR_SIZE)
        for (fatIndex in 0 until NUM_FATS) {
            val fatStartLba = PARTITION_START_LBA + RESERVED_SECTORS + fatIndex.toLong() * sectorsPerFat
            val basePercent = if (fatIndex == 0) 20 else 55
            onProgress(basePercent, "Writing FAT table ${fatIndex + 1} of $NUM_FATS ($sectorsPerFat sectors)...")

            var written = 0L
            while (written < sectorsPerFat) {
                val count = minOf(CHUNK_SECTORS.toLong(), sectorsPerFat - written).toInt()
                val buf = if (written == 0L) {
                    ByteArray(count * SECTOR_SIZE).also {
                        val b = ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN)
                        b.putInt(0x0FFFFFF8) // Media descriptor
                        b.putInt(0xFFFFFFFF.toInt()) // Clean shutdown
                        b.putInt(0x0FFFFFFF) // Root directory cluster EOC
                    }
                } else if (count == CHUNK_SECTORS) {
                    zeroChunk
                } else {
                    ByteArray(count * SECTOR_SIZE)
                }

                driver.writeSectors(fatStartLba + written, buf)
                written += count

                val pct = basePercent + ((written.toDouble() / sectorsPerFat) * 32).toInt()
                onProgress(pct.coerceAtMost(90), "Writing FAT table ${fatIndex + 1}: $written / $sectorsPerFat sectors")
            }
        }

        // Clear root directory cluster (cluster 2) and add volume label entry
        onProgress(93, "Initializing root directory...")
        val rootLba = PARTITION_START_LBA + dataStartOffset
        val rootCluster = ByteArray(sectorsPerCluster * SECTOR_SIZE)
        if (label != "NO NAME    ") {
            System.arraycopy(label.toByteArray(Charsets.US_ASCII), 0, rootCluster, 0, 11)
            rootCluster[11] = 0x08 // ATTR_VOLUME_ID
        }
        driver.writeSectors(rootLba, rootCluster)

        onProgress(100, "Done! SD card formatted to FAT32 ($label).")
    }

    private fun sanitizeLabel(input: String): String {
        val cleaned = input.uppercase()
            .replace(Regex("[^A-Z0-9 _-]"), "")
            .trim()
            .ifEmpty { "NO NAME" }
        return cleaned.take(11).padEnd(11, ' ')
    }

    private fun calculateFatSize(partitionSectors: Long, sectorsPerCluster: Int): Long {
        // Iterate briefly to converge on exact FAT32 table length in sectors
        var fatSize = 0L
        repeat(6) {
            val dataSectors = partitionSectors - RESERVED_SECTORS - NUM_FATS * fatSize
            val clusters = dataSectors / sectorsPerCluster
            val fatBytes = (clusters + 2L) * 4L
            fatSize = ceil(fatBytes.toDouble() / SECTOR_SIZE).toLong()
        }
        return fatSize
    }

    private fun buildMbr(startLba: Long, sectorCount: Long): ByteArray {
        val mbr = ByteArray(SECTOR_SIZE)
        val buf = ByteBuffer.wrap(mbr).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(446)
        buf.put(0x00.toByte()) // Non-bootable
        buf.put(0xFE.toByte()); buf.put(0xFF.toByte()); buf.put(0xFF.toByte()) // CHS start (LBA used)
        buf.put(0x0C.toByte()) // FAT32 with LBA
        buf.put(0xFE.toByte()); buf.put(0xFF.toByte()); buf.put(0xFF.toByte()) // CHS end
        buf.putInt(startLba.toInt())
        buf.putInt(sectorCount.coerceAtMost(0xFFFFFFFFL).toInt())
        mbr[510] = 0x55.toByte()
        mbr[511] = 0xAA.toByte()
        return mbr
    }

    private fun buildBootSector(
        hiddenSectors: Long,
        totalPartitionSectors: Long,
        sectorsPerCluster: Int,
        sectorsPerFat: Long,
        volumeSerial: Int,
        label11: String
    ): ByteArray {
        val sector = ByteArray(SECTOR_SIZE)
        val buf = ByteBuffer.wrap(sector).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0xEB.toByte()); buf.put(0x58.toByte()); buf.put(0x90.toByte()) // Jump boot
        buf.put("MSWIN4.1".toByteArray(Charsets.US_ASCII))
        buf.putShort(SECTOR_SIZE.toShort())
        buf.put(sectorsPerCluster.toByte())
        buf.putShort(RESERVED_SECTORS.toShort())
        buf.put(NUM_FATS.toByte())
        buf.putShort(0) // Root entry count (0 for FAT32)
        buf.putShort(0) // Total sectors 16 (0 for FAT32)
        buf.put(0xF8.toByte()) // Media descriptor (fixed/removable)
        buf.putShort(0) // FAT size 16 (0 for FAT32)
        buf.putShort(63) // Sectors per track
        buf.putShort(255) // Number of heads
        buf.putInt(hiddenSectors.toInt())
        buf.putInt(totalPartitionSectors.coerceAtMost(0xFFFFFFFFL).toInt())
        buf.putInt(sectorsPerFat.toInt())
        buf.putShort(0) // Ext flags
        buf.putShort(0) // FS version 0.0
        buf.putInt(ROOT_CLUSTER)
        buf.putShort(FSINFO_SECTOR.toShort())
        buf.putShort(BACKUP_BOOT_SECTOR.toShort())
        buf.position(buf.position() + 12) // Reserved
        buf.put(0x80.toByte()) // Drive number
        buf.put(0x00.toByte()) // Reserved
        buf.put(0x29.toByte()) // Extended boot signature
        buf.putInt(volumeSerial)
        buf.put(label11.toByteArray(Charsets.US_ASCII))
        buf.put("FAT32   ".toByteArray(Charsets.US_ASCII))
        sector[510] = 0x55.toByte()
        sector[511] = 0xAA.toByte()
        return sector
    }

    private fun buildFsInfo(freeClusters: Long): ByteArray {
        val sector = ByteArray(SECTOR_SIZE)
        val buf = ByteBuffer.wrap(sector).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(0x41615252) // Lead signature
        buf.position(484)
        buf.putInt(0x61417272) // Struct signature
        buf.putInt(freeClusters.coerceAtMost(0xFFFFFFFFL).toInt())
        buf.putInt(3) // Next free cluster hint
        buf.position(508)
        buf.putInt(0xAA550000.toInt()) // Trail signature
        return sector
    }
}

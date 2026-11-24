package com.smsoft.carnavigationhelper.vehicle.ota

import com.smsoft.carnavigationhelper.vehicle.u16
import com.smsoft.carnavigationhelper.vehicle.u32
import com.smsoft.carnavigationhelper.vehicle.u8
import java.security.MessageDigest

// The adapter firmware package (.cnota) of OTA_PROTOCOL.md "CONTRACT v3" (unchanged since v1), section 2. Pure Kotlin.
// The app does NOT verify the Ed25519 signature (the adapter does, before it touches flash). It only reads the header,
// shows what the package is, and refuses packages that are obviously wrong, so a broken file never starts a session.
object OtaFormat {
    const val CONTRACT_VERSION = 3
    const val HEADER_SIZE = 128
    const val SIGNATURE_SIZE = 64
    const val BEGIN_SIZE = 1 + HEADER_SIZE + SIGNATURE_SIZE
    const val MIN_IMAGE = 64L
    const val MAX_IMAGE = 1_048_576L
    const val EXTENSION = "cnota"
    const val FOLDER = "carnav-firmware"

    const val FLAG_TX_ENABLED = 1L
    const val FLAG_MOCK_BUILD = 2L
    const val RESERVED_FLAG_MASK = 0xFFFFFFFCL

    // Boards (table 2.3). Board 3 (WICAN_C3) has no OTA image
    const val BOARD_WICAN_S3_V300 = 1L
    const val BOARD_WICAN_PRO_S3 = 2L
    const val BOARD_WICAN_C3 = 3L

    val MAGIC = "CNOTAHDR".toByteArray(Charsets.US_ASCII)

    fun boardName(board: Long): String = when (board) {
        BOARD_WICAN_S3_V300 -> "WICAN_S3_V300"
        BOARD_WICAN_PRO_S3 -> "WICAN_PRO_S3"
        BOARD_WICAN_C3 -> "WICAN_C3"
        else -> "board $board"
    }
}

// Why a package is refused by the app (before anything is sent). The UI maps these to texts
enum class OtaPackageProblem {
    TOO_SHORT, // less than a header: not a package, or cut off
    BAD_MAGIC,
    BAD_FORMAT, // format_version, header_len or sig_alg is not the one of contract v1
    UNKNOWN_BOARD, // a board that has no OTA image
    BAD_IMAGE_SIZE, // image_len outside 64 .. 1 MiB
    TRUNCATED, // the file is shorter than header + image + signature
    SIZE_MISMATCH, // the file is longer than header + image + signature
    TX_ENABLED, // CAN transmit builds are never installed over the air
    BAD_FLAGS, // reserved flag bits set
    BAD_FIELDS, // reserved bytes, key id 0, version string
    HASH_MISMATCH, // SHA-256 of the image differs from the header
    BOARD_MISMATCH, // the package is for another board than the connected adapter
    UNREADABLE, // the file can not be read
}

data class OtaHeader(
    val formatVersion: Int,
    val headerLen: Int,
    val boardId: Long,
    val fwVersion: Long,
    val imageLen: Long,
    val flags: Long,
    val keyId: Int,
    val sigAlg: Int,
    val imageSha256: ByteArray,
    val versionStr: String,
) {
    val txEnabled: Boolean get() = flags and OtaFormat.FLAG_TX_ENABLED != 0L
    val mockBuild: Boolean get() = flags and OtaFormat.FLAG_MOCK_BUILD != 0L

    // Key ids 0xF0..0xFF are the public test keys: such a package is a test build, never a production one
    val testKey: Boolean get() = keyId >= 0xF0

    override fun equals(other: Any?): Boolean = other is OtaHeader && formatVersion == other.formatVersion &&
        headerLen == other.headerLen && boardId == other.boardId && fwVersion == other.fwVersion &&
        imageLen == other.imageLen && flags == other.flags && keyId == other.keyId && sigAlg == other.sigAlg &&
        imageSha256.contentEquals(other.imageSha256) && versionStr == other.versionStr

    override fun hashCode(): Int = (fwVersion xor imageLen).toInt() * 31 + versionStr.hashCode()
}

// A package that passed every check of the app. header and signature go out in BEGIN, the image in chunks
class OtaPackage(val header: OtaHeader, val headerBytes: ByteArray, val signature: ByteArray, val image: ByteArray) {
    val totalSize: Int get() = OtaFormat.HEADER_SIZE + image.size + OtaFormat.SIGNATURE_SIZE

    // The BEGIN command (193 bytes): 0x01 | header | signature
    fun beginCommand(): ByteArray = byteArrayOf(OtaOp.BEGIN.toByte()) + headerBytes + signature
}

sealed interface OtaParse {
    data class Ok(val pkg: OtaPackage) : OtaParse
    data class Bad(val problem: OtaPackageProblem) : OtaParse
}

// The result of looking only at the start of a file (the list of packages): the header when it is plausible, else why not
data class OtaPeek(val header: OtaHeader?, val problem: OtaPackageProblem?)

object OtaPackageParser {
    private sealed interface HeaderResult {
        data class Ok(val header: OtaHeader) : HeaderResult
        data class Bad(val problem: OtaPackageProblem) : HeaderResult
    }

    private fun readHeader(b: ByteArray): HeaderResult {
        if (b.size < OtaFormat.HEADER_SIZE) return HeaderResult.Bad(OtaPackageProblem.TOO_SHORT)
        for (i in OtaFormat.MAGIC.indices) {
            if (b[i] != OtaFormat.MAGIC[i]) return HeaderResult.Bad(OtaPackageProblem.BAD_MAGIC)
        }
        val format = b.u16(8)
        val headerLen = b.u16(10)
        val sigAlg = b.u8(29)
        if (format != 1 || headerLen != OtaFormat.HEADER_SIZE || sigAlg != 1) return HeaderResult.Bad(OtaPackageProblem.BAD_FORMAT)
        val board = b.u32(12)
        if (board != OtaFormat.BOARD_WICAN_S3_V300 && board != OtaFormat.BOARD_WICAN_PRO_S3) {
            return HeaderResult.Bad(OtaPackageProblem.UNKNOWN_BOARD)
        }
        val imageLen = b.u32(20)
        if (imageLen < OtaFormat.MIN_IMAGE || imageLen > OtaFormat.MAX_IMAGE) return HeaderResult.Bad(OtaPackageProblem.BAD_IMAGE_SIZE)
        val flags = b.u32(24)
        if (flags and OtaFormat.FLAG_TX_ENABLED != 0L) return HeaderResult.Bad(OtaPackageProblem.TX_ENABLED)
        if (flags and OtaFormat.RESERVED_FLAG_MASK != 0L) return HeaderResult.Bad(OtaPackageProblem.BAD_FLAGS)
        val keyId = b.u8(28)
        if (keyId == 0 || b.u16(30) != 0) return HeaderResult.Bad(OtaPackageProblem.BAD_FIELDS)
        for (i in 96 until 128) if (b[i].toInt() != 0) return HeaderResult.Bad(OtaPackageProblem.BAD_FIELDS)
        val version = versionString(b) ?: return HeaderResult.Bad(OtaPackageProblem.BAD_FIELDS)
        return HeaderResult.Ok(
            OtaHeader(
                formatVersion = format, headerLen = headerLen, boardId = board, fwVersion = b.u32(16), imageLen = imageLen,
                flags = flags, keyId = keyId, sigAlg = sigAlg, imageSha256 = b.copyOfRange(32, 64), versionStr = version,
            ),
        )
    }

    // 1..31 printable ASCII characters, NUL-terminated, NUL-padded
    private fun versionString(b: ByteArray): String? {
        var end = 64
        while (end < 96 && b[end].toInt() != 0) end++
        if (end == 64 || end == 96) return null
        for (i in end until 96) if (b[i].toInt() != 0) return null
        for (i in 64 until end) if (b[i] < 0x20 || b[i] > 0x7E) return null
        return String(b, 64, end - 64, Charsets.US_ASCII)
    }

    // The start of a file (at least the 128 header bytes) and the size of the whole file: what the list of packages
    // shows without hashing every file. The hash is checked by parse() when the package is chosen
    fun peek(start: ByteArray, fileSize: Long): OtaPeek =
        when (val r = readHeader(start)) {
            is HeaderResult.Bad -> OtaPeek(null, r.problem)
            is HeaderResult.Ok -> {
                val expected = OtaFormat.HEADER_SIZE.toLong() + r.header.imageLen + OtaFormat.SIGNATURE_SIZE
                when {
                    fileSize < expected -> OtaPeek(r.header, OtaPackageProblem.TRUNCATED)
                    fileSize > expected -> OtaPeek(r.header, OtaPackageProblem.SIZE_MISMATCH)
                    else -> OtaPeek(r.header, null)
                }
            }
        }

    // The whole file: every check of the app, including the SHA-256 of the image against the header
    fun parse(bytes: ByteArray): OtaParse {
        val header = when (val r = readHeader(bytes)) {
            is HeaderResult.Bad -> return OtaParse.Bad(r.problem)
            is HeaderResult.Ok -> r.header
        }
        val expected = OtaFormat.HEADER_SIZE.toLong() + header.imageLen + OtaFormat.SIGNATURE_SIZE
        if (bytes.size < expected) return OtaParse.Bad(OtaPackageProblem.TRUNCATED)
        if (bytes.size > expected) return OtaParse.Bad(OtaPackageProblem.SIZE_MISMATCH)
        val imageEnd = OtaFormat.HEADER_SIZE + header.imageLen.toInt()
        val image = bytes.copyOfRange(OtaFormat.HEADER_SIZE, imageEnd)
        if (!MessageDigest.getInstance("SHA-256").digest(image).contentEquals(header.imageSha256)) {
            return OtaParse.Bad(OtaPackageProblem.HASH_MISMATCH)
        }
        return OtaParse.Ok(
            OtaPackage(header, bytes.copyOfRange(0, OtaFormat.HEADER_SIZE), bytes.copyOfRange(imageEnd, bytes.size), image),
        )
    }

    // A package for another board than the connected adapter is refused
    fun boardProblem(header: OtaHeader, adapterBoard: Long?): OtaPackageProblem? =
        if (adapterBoard != null && adapterBoard != header.boardId) OtaPackageProblem.BOARD_MISMATCH else null
}

package moe.shizuku.manager.cachetranslator

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import moe.shizuku.manager.utils.DiagnosticsLogStore
import moe.shizuku.manager.utils.ShizukuShell
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream

enum class CacheFormatOverride(val label: String) {
    AUTO("Auto"),
    ABX_XML("ABX / XML"),
    PROTOBUF("Protobuf"),
    SQLITE("SQLite DB"),
    HTTP_CACHE("HTTP Cache"),
    JSON_TEXT("JSON / Text"),
    STRINGS("Strings"),
    HEX("Hex Dump")
}

data class CacheFileEntry(
    val path: String,
    val name: String,
    val appPackage: String,
    val sizeBytes: Long,
    val hintFormat: String
)

data class TranslationResult(
    val sourceLabel: String,
    val detectedFormat: String,
    val sizeBytes: Long,
    val compressionNote: String,
    val translatedText: String,
    val extractedStrings: String,
    val hexPreview: String
)

/**
 * Shizuku Cache Translator Engine.
 * Discovers app/system cache files via Shizuku and translates raw binary cache formats
 * (Android ABX binary XML, AXML, Protobuf wire format, SQLite DBs, Chromium SimpleCache,
 * OkHttp HTTP caches, Gzip/Zlib payloads, Java serialization, JSON, Media headers, and strings/hex)
 * into clean, human-readable output.
 */
object CacheTranslatorEngine {

    private const val MAX_READ_BYTES = 524_288

    suspend fun scanDeviceCaches(): List<CacheFileEntry> = withContext(Dispatchers.IO) {
        if (!ShizukuShell.isAvailable()) return@withContext emptyList()
        val isRoot = ShizukuShell.isRoot()
        val d = "$"
        val rootScan = if (isRoot) {
            """
            find /data/data/*/cache /data/data/*/shared_prefs /data/system/package_cache -maxdepth 2 -type f -size +0c 2>/dev/null | head -n 140 | while IFS= read -r f; do
              sz=${d}(wc -c < "${d}f" 2>/dev/null || echo 0)
              echo "${d}sz|${d}f"
            done
            """.trimIndent()
        } else {
            ""
        }

        val script = """
            for base in /sdcard/Android/data/*/cache /sdcard/Android/data/*/files /sdcard/Android/media/* /data/local/tmp /data/anr /data/tombstones; do
              [ -d "${d}base" ] || continue
              case "${d}base" in
                */.shizuku_*) continue ;;
              esac
              find "${d}base" -maxdepth 3 -type f -size +0c 2>/dev/null | head -n 45 | while IFS= read -r f; do
                [ -r "${d}f" ] || continue
                case "${d}f" in
                  */.shizuku_*/*) continue ;;
                esac
                sz=${d}(wc -c < "${d}f" 2>/dev/null || echo 0)
                echo "${d}sz|${d}f"
              done
            done | head -n 220
            $rootScan
        """.trimIndent()

        val out = ShizukuShell.exec(script, timeoutMs = 25_000L).stdout
        val list = ArrayList<CacheFileEntry>()
        val seen = HashSet<String>()
        out.lineSequence().forEach { line ->
            val sep = line.indexOf('|')
            if (sep <= 0) return@forEach
            val sz = line.substring(0, sep).trim().toLongOrNull() ?: 0L
            val path = line.substring(sep + 1).trim()
            if (path.isEmpty() || !seen.add(path)) return@forEach
            val name = path.substringAfterLast('/')
            val pkg = extractPackageFromPath(path)
            list.add(
                CacheFileEntry(
                    path = path,
                    name = name,
                    appPackage = pkg,
                    sizeBytes = sz,
                    hintFormat = guessHintFromName(name, path)
                )
            )
        }
        DiagnosticsLogStore.record("CacheTranslator", "Scanned ${list.size} cache files")
        list.sortedWith(compareBy<CacheFileEntry> { it.appPackage }.thenByDescending { it.sizeBytes })
    }

    suspend fun translatePath(
        context: Context,
        path: String,
        overrideFormat: CacheFormatOverride = CacheFormatOverride.AUTO
    ): TranslationResult = withContext(Dispatchers.IO) {
        val raw = readBytesFromPath(path)
            ?: return@withContext TranslationResult(
                sourceLabel = path,
                detectedFormat = "Unreadable",
                sizeBytes = 0L,
                compressionNote = "",
                translatedText = "Unable to read $path via Shizuku shell (uid=${runCatching { rikka.shizuku.Shizuku.getUid() }.getOrDefault(-1)}).",
                extractedStrings = "",
                hexPreview = ""
            )
        translateBytes(context, path, raw, overrideFormat)
    }

    suspend fun translateUri(
        context: Context,
        uri: Uri,
        displayName: String,
        overrideFormat: CacheFormatOverride = CacheFormatOverride.AUTO
    ): TranslationResult = withContext(Dispatchers.IO) {
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(MAX_READ_BYTES)
            val read = input.read(buf)
            if (read <= 0) ByteArray(0) else buf.copyOf(read)
        } ?: ByteArray(0)
        translateBytes(context, displayName, bytes, overrideFormat)
    }

    private suspend fun readBytesFromPath(path: String): ByteArray? = withContext(Dispatchers.IO) {
        val f = File(path)
        if (f.canRead() && f.isFile) {
            return@withContext runCatching {
                f.inputStream().use { ins ->
                    val len = minOf(f.length().toInt().coerceAtLeast(0), MAX_READ_BYTES)
                    val buf = ByteArray(len)
                    var off = 0
                    while (off < len) {
                        val r = ins.read(buf, off, len - off)
                        if (r <= 0) break
                        off += r
                    }
                    buf.copyOf(off)
                }
            }.getOrNull()
        }
        if (!ShizukuShell.isAvailable()) return@withContext null
        val q = ShizukuShell.shellQuote(path)
        val res = ShizukuShell.exec("dd if=$q bs=512 count=1024 2>/dev/null | base64", timeoutMs = 20_000L)
        if (!res.isSuccess || res.stdout.isBlank()) return@withContext null
        return@withContext runCatching {
            val cleaned = res.stdout.replace("\n", "").replace("\r", "").trim()
            Base64.decode(cleaned, Base64.DEFAULT)
        }.getOrNull()
    }

    fun translateBytes(
        context: Context,
        sourceLabel: String,
        rawBytes: ByteArray,
        overrideFormat: CacheFormatOverride = CacheFormatOverride.AUTO
    ): TranslationResult {
        if (rawBytes.isEmpty()) {
            return TranslationResult(sourceLabel, "Empty (0 B)", 0L, "", "(empty file)", "", "")
        }

        // Attempt transparent decompression for Gzip / Zlib unless user explicitly asked for HEX
        var payload = rawBytes
        var compNote = ""
        if (overrideFormat != CacheFormatOverride.HEX) {
            if (isGzip(rawBytes)) {
                runCatching {
                    GZIPInputStream(ByteArrayInputStream(rawBytes)).use { it.readBytes() }
                }.onSuccess { dec ->
                    if (dec.isNotEmpty()) {
                        payload = dec.take(MAX_READ_BYTES).toByteArray()
                        compNote = "GZIP decompressed (${rawBytes.size} B → ${dec.size} B)"
                    }
                }
            } else if (isZlib(rawBytes)) {
                runCatching {
                    InflaterInputStream(ByteArrayInputStream(rawBytes)).use { it.readBytes() }
                }.onSuccess { dec ->
                    if (dec.isNotEmpty()) {
                        payload = dec.take(MAX_READ_BYTES).toByteArray()
                        compNote = "ZLIB decompressed (${rawBytes.size} B → ${dec.size} B)"
                    }
                }
            }
        }

        val strings = extractPrintableStrings(payload)
        val hex = formatHexDump(rawBytes)

        val (format, translated) = when (overrideFormat) {
            CacheFormatOverride.HEX -> "Hex Dump" to hex
            CacheFormatOverride.STRINGS -> "Extracted Strings" to strings.ifEmpty { "(no printable strings found)" }
            CacheFormatOverride.ABX_XML -> {
                if (isAbx(payload)) "Android Binary XML (ABX)" to decodeAbx(payload)
                else if (isAxml(payload)) "Android Compiled XML (AXML)" to decodeAxmlStrings(payload)
                else "UTF-8 XML / Text" to payload.toString(Charsets.UTF_8)
            }
            CacheFormatOverride.PROTOBUF -> "Protobuf Wire" to decodeProtobuf(payload)
            CacheFormatOverride.SQLITE -> "SQLite Database" to decodeSqlite(context, payload)
            CacheFormatOverride.HTTP_CACHE -> "HTTP / Cache Entry" to decodeHttpOrSimpleCache(payload)
            CacheFormatOverride.JSON_TEXT -> "JSON / Text" to formatJsonOrText(payload)
            CacheFormatOverride.AUTO -> autoTranslate(context, sourceLabel, payload, strings, hex)
        }

        return TranslationResult(
            sourceLabel = sourceLabel,
            detectedFormat = format,
            sizeBytes = rawBytes.size.toLong(),
            compressionNote = compNote,
            translatedText = translated,
            extractedStrings = strings,
            hexPreview = hex
        )
    }

    private fun autoTranslate(
        context: Context,
        sourceLabel: String,
        data: ByteArray,
        strings: String,
        hex: String
    ): Pair<String, String> {
        // 1. SQLite 3
        if (isSqlite(data)) {
            return "SQLite 3 Database" to decodeSqlite(context, data)
        }
        // 2. Android Binary XML (ABX)
        if (isAbx(data)) {
            return "Android Binary XML (ABX)" to decodeAbx(data)
        }
        // 3. Android Compiled AXML
        if (isAxml(data)) {
            return "Android Compiled AXML" to decodeAxmlStrings(data)
        }
        // 4. Chromium SimpleCache entry
        if (isSimpleCache(data)) {
            return "Chromium SimpleCache Entry" to decodeHttpOrSimpleCache(data)
        }
        // 5. Java Object Serialization
        if (isJavaSerial(data)) {
            return "Java Serialized Stream" to decodeJavaSerial(data, strings)
        }
        // 6. Media / DEX / Binary signatures
        detectMediaOrBinarySignature(data)?.let { (fmt, desc) ->
            return fmt to "$desc\n\n--- Extracted Embedded Strings ---\n${strings.ifEmpty { "(none)" }}"
        }
        // 7. Readable UTF-8 Text / JWT / JSON / HTTP / XML
        if (looksMostlyPrintableText(data)) {
            val txt = data.toString(Charsets.UTF_8).trim()
            if (txt.count { it == '.' } == 2 && !txt.contains('\n') && txt.startsWith("eyJ")) {
                decodeJwt(txt)?.let { return "JWT Token" to it }
            }
            if (txt.startsWith("{") || txt.startsWith("[")) {
                val pretty = prettyJson(txt)
                if (pretty != null) return "JSON" to pretty
            }
            if (txt.startsWith("HTTP/") || sourceLabel.endsWith(".0")) {
                return "HTTP / OkHttp Cache" to decodeHttpOrSimpleCache(data)
            }
            if (txt.startsWith("<")) {
                return "XML / HTML" to txt
            }
            return "UTF-8 Text / Log" to txt
        }
        // 8. Schema-less Protobuf Wire Format
        val protoAttempt = tryDecodeProtobufIfValid(data)
        if (protoAttempt != null) {
            return "Protobuf Wire Format" to protoAttempt
        }
        // 9. Fallback: Strings + Hex
        val combined = buildString {
            appendLine("Format: Binary / Custom Cache Payload (${data.size} B)")
            appendLine()
            appendLine("--- Decoded Printable Strings ---")
            appendLine(strings.ifEmpty { "(no ASCII/UTF-16 strings >= 4 chars)" })
            appendLine()
            appendLine("--- Hex Preview ---")
            appendLine(hex.lineSequence().take(48).joinToString("\n"))
        }
        return "Binary Cache (Strings + Hex)" to combined
    }

    private fun decodeJwt(token: String): String? {
        val parts = token.split('.')
        if (parts.size != 3) return null
        fun decodeB64Url(s: String): String {
            val bytes = Base64.decode(s, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            val str = bytes.toString(Charsets.UTF_8)
            return prettyJson(str) ?: str
        }
        return runCatching {
            val hdr = decodeB64Url(parts[0])
            val pay = decodeB64Url(parts[1])
            "=== JWT Header ===\n$hdr\n\n=== JWT Claims Payload ===\n$pay\n\n=== Signature (${parts[2].length} chars) ===\n${parts[2]}"
        }.getOrNull()
    }

    private fun isGzip(b: ByteArray): Boolean = b.size >= 2 && b[0] == 0x1F.toByte() && b[1] == 0x8B.toByte()
    private fun isZlib(b: ByteArray): Boolean = b.size >= 2 && b[0] == 0x78.toByte() &&
        (b[1] == 0x9C.toByte() || b[1] == 0xDA.toByte() || b[1] == 0x01.toByte())
    private fun isAbx(b: ByteArray): Boolean = b.size >= 4 && b[0] == 'A'.code.toByte() && b[1] == 'B'.code.toByte() && b[2] == 'X'.code.toByte() && b[3] == 0.toByte()
    private fun isAxml(b: ByteArray): Boolean = b.size >= 8 && b[0] == 0x03.toByte() && b[1] == 0x00.toByte() && b[2] == 0x08.toByte() && b[3] == 0x00.toByte()
    private fun isSqlite(b: ByteArray): Boolean = b.size >= 16 && b.copyOfRange(0, 15).toString(Charsets.US_ASCII) == "SQLite format 3"
    private fun isJavaSerial(b: ByteArray): Boolean = b.size >= 4 && b[0] == 0xAC.toByte() && b[1] == 0xED.toByte() && b[2] == 0x00.toByte() && b[3] == 0x05.toByte()
    private fun isSimpleCache(b: ByteArray): Boolean = b.size >= 24 &&
        b[0] == 0x30.toByte() && b[1] == 0x5C.toByte() && b[2] == 0x72.toByte() && b[3] == 0xA7.toByte() &&
        b[4] == 0x1B.toByte() && b[5] == 0x6D.toByte() && b[6] == 0xFB.toByte() && b[7] == 0xFC.toByte()

    private fun looksMostlyPrintableText(b: ByteArray): Boolean {
        val sample = minOf(b.size, 2048)
        if (sample == 0) return false
        var bad = 0
        for (i in 0 until sample) {
            val c = b[i].toInt() and 0xFF
            val ok = (c in 0x20..0x7E) || c == 0x09 || c == 0x0A || c == 0x0D || c >= 0x80
            if (!ok) bad++
        }
        return bad <= (sample * 0.04)
    }

    private fun prettyJson(raw: String): String? = runCatching {
        val t = raw.trim()
        if (t.startsWith("{")) JSONObject(t).toString(2)
        else if (t.startsWith("[")) JSONArray(t).toString(2)
        else null
    }.getOrNull()

    private fun formatJsonOrText(b: ByteArray): String {
        val s = b.toString(Charsets.UTF_8)
        return prettyJson(s) ?: s
    }

    /**
     * Decodes Android 12+ Binary XML (`ABX\0`).
     */
    private fun decodeAbx(data: ByteArray): String {
        val bb = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        if (data.size < 4) return "Truncated ABX"
        bb.position(4)
        val interned = ArrayList<String>()
        val sb = StringBuilder()
        var depth = 0
        var inOpenTag = false

        fun indent(): String = "  ".repeat(depth.coerceAtLeast(0))

        fun readUtf(): String {
            if (bb.remaining() < 2) return ""
            val len = bb.short.toInt() and 0xFFFF
            if (len > bb.remaining()) return ""
            val bytes = ByteArray(len)
            bb.get(bytes)
            return bytes.toString(Charsets.UTF_8)
        }

        fun readInterned(): String {
            if (bb.remaining() < 2) return ""
            val idx = bb.short.toInt() and 0xFFFF
            return if (idx < interned.size) {
                interned[idx]
            } else {
                val s = readUtf()
                interned.add(s)
                s
            }
        }

        return runCatching {
            while (bb.hasRemaining()) {
                val token = bb.get().toInt() and 0xFF
                val event = token and 0x0F
                val type = (token ushr 4) and 0x0F

                when (event) {
                    0 -> sb.appendLine("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>")
                    1 -> {
                        if (inOpenTag) {
                            sb.appendLine(">")
                            inOpenTag = false
                        }
                        break
                    }
                    2 -> {
                        if (inOpenTag) sb.appendLine(">")
                        val tag = if (type == 3) readInterned() else readUtf()
                        sb.append("${indent()}<$tag")
                        depth++
                        inOpenTag = true
                    }
                    3 -> {
                        val tag = if (type == 3) readInterned() else readUtf()
                        depth = (depth - 1).coerceAtLeast(0)
                        if (inOpenTag) {
                            sb.appendLine(" />")
                            inOpenTag = false
                        } else {
                            sb.appendLine("${indent()}</$tag>")
                        }
                    }
                    15 -> {
                        val attr = readInterned()
                        val valStr = when (type) {
                            1 -> "null"
                            2 -> readUtf()
                            3 -> readInterned()
                            4 -> {
                                val n = bb.short.toInt() and 0xFFFF
                                val arr = ByteArray(minOf(n, bb.remaining()))
                                bb.get(arr)
                                arr.joinToString("") { "%02x".format(it) }
                            }
                            5 -> {
                                val n = bb.short.toInt() and 0xFFFF
                                val arr = ByteArray(minOf(n, bb.remaining()))
                                bb.get(arr)
                                Base64.encodeToString(arr, Base64.NO_WRAP)
                            }
                            6 -> bb.int.toString()
                            7 -> "0x" + Integer.toHexString(bb.int)
                            8 -> bb.long.toString()
                            9 -> "0x" + java.lang.Long.toHexString(bb.long)
                            10 -> bb.float.toString()
                            11 -> bb.double.toString()
                            12 -> "true"
                            13 -> "false"
                            else -> ""
                        }
                        sb.append(" $attr=\"$valStr\"")
                    }
                    4, 5, 9 -> {
                        if (inOpenTag) {
                            sb.append(">")
                            inOpenTag = false
                        }
                        val txt = readUtf()
                        if (event == 9) sb.appendLine("${indent()}<!-- $txt -->") else sb.append(txt)
                    }
                    else -> {
                        if (type == 2) readUtf() else if (type == 3) readInterned()
                    }
                }
            }
            sb.toString().ifBlank { "(empty ABX document)" }
        }.getOrElse { err ->
            "ABX partial decode (${err.message}):\n$sb"
        }
    }

    private fun decodeAxmlStrings(data: ByteArray): String {
        val strs = extractAxmlAndUtf16Strings(data)
        return buildString {
            appendLine("Android Compiled Binary XML (AXML · ${data.size} B)")
            appendLine("Extracted Tag & Attribute String Table:")
            strs.forEachIndexed { idx, s -> appendLine("  [$idx] $s") }
        }
    }

    private fun decodeSqlite(context: Context, data: ByteArray): String {
        val tmp = File(context.cacheDir, "cache_translator_tmp.db")
        return try {
            tmp.writeBytes(data)
            val db = SQLiteDatabase.openDatabase(tmp.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            db.use { d ->
                val out = StringBuilder()
                val tables = ArrayList<String>()
                d.rawQuery("SELECT name, sql FROM sqlite_master WHERE type IN ('table','view') ORDER BY name", null).use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(0) ?: continue
                        val sql = c.getString(1).orEmpty()
                        tables.add(name)
                        out.appendLine("TABLE $name")
                        if (sql.isNotEmpty()) out.appendLine("  Schema: $sql")
                    }
                }
                out.appendLine()
                for (t in tables.take(20)) {
                    if (t == "android_metadata" || t == "sqlite_sequence") continue
                    runCatching {
                        val safeT = t.replace("\"", "\"\"")
                        d.rawQuery("SELECT COUNT(*) FROM \"$safeT\"", null).use { cntCur ->
                            val cnt = if (cntCur.moveToFirst()) cntCur.getLong(0) else 0L
                            out.appendLine("=== $t ($cnt rows) ===")
                        }
                        d.rawQuery("SELECT * FROM \"$safeT\" LIMIT 20", null).use { rCur ->
                            val cols = rCur.columnNames
                            var rowNum = 0
                            while (rCur.moveToNext()) {
                                rowNum++
                                val rowMap = cols.mapIndexed { i, col ->
                                    val v = when (rCur.getType(i)) {
                                        android.database.Cursor.FIELD_TYPE_NULL -> "null"
                                        android.database.Cursor.FIELD_TYPE_INTEGER -> rCur.getLong(i).toString()
                                        android.database.Cursor.FIELD_TYPE_FLOAT -> rCur.getDouble(i).toString()
                                        android.database.Cursor.FIELD_TYPE_BLOB -> "<BLOB ${rCur.getBlob(i)?.size ?: 0}B>"
                                        else -> rCur.getString(i)?.take(140) ?: ""
                                    }
                                    "$col=$v"
                                }.joinToString(" | ")
                                out.appendLine("  #$rowNum: $rowMap")
                            }
                        }
                        out.appendLine()
                    }
                }
                out.toString().ifBlank { "(empty SQLite database)" }
            }
        } catch (t: Throwable) {
            "SQLite truncated or encrypted (${t.message}).\n\nFallback Strings:\n${extractPrintableStrings(data)}"
        } finally {
            tmp.delete()
        }
    }

    private fun decodeHttpOrSimpleCache(data: ByteArray): String {
        val sb = StringBuilder()
        if (isSimpleCache(data) && data.size >= 24) {
            val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            bb.position(8)
            val version = bb.int
            val keyLen = bb.int
            val keyHash = bb.int
            sb.appendLine("Chromium SimpleCache v$version (keyHash=0x${Integer.toHexString(keyHash)}, keyLen=$keyLen)")
            if (keyLen in 1..4096 && 24 + keyLen <= data.size) {
                val key = data.copyOfRange(24, 24 + keyLen).toString(Charsets.UTF_8)
                sb.appendLine("Cache Key / URL: $key")
            }
            sb.appendLine()
        }
        val text = data.toString(Charsets.UTF_8)
        val cleaned = text.replace(Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]"), " ")
        sb.append(cleaned.take(24_000))
        return sb.toString()
    }

    private fun decodeJavaSerial(data: ByteArray, strings: String): String {
        return buildString {
            appendLine("Java Object Serialization Stream (magic AC ED 00 05 · ${data.size} B)")
            appendLine()
            appendLine("Decoded Class / Field / String Entries:")
            appendLine(strings.ifEmpty { "(none)" })
        }
    }

    private fun tryDecodeProtobufIfValid(data: ByteArray): String? {
        if (data.size < 4) return null
        val sb = StringBuilder()
        val parsed = parseProtobufInto(data, 0, data.size, 0, sb)
        if (!parsed.valid || parsed.bytesConsumed < (data.size * 0.65) || parsed.fieldCount == 0) {
            return null
        }
        return "Schema-less Protobuf Wire Decode (${parsed.fieldCount} top fields, ${parsed.bytesConsumed}/${data.size} B):\n\n$sb"
    }

    private fun decodeProtobuf(data: ByteArray): String {
        val sb = StringBuilder()
        val parsed = parseProtobufInto(data, 0, data.size, 0, sb)
        return if (parsed.fieldCount == 0) {
            "Not valid Protobuf wire stream.\n\nStrings:\n${extractPrintableStrings(data)}"
        } else {
            "Protobuf Wire Decode (${parsed.bytesConsumed}/${data.size} B):\n\n$sb"
        }
    }

    private data class ProtoParseStats(val valid: Boolean, val bytesConsumed: Int, val fieldCount: Int)

    private fun parseProtobufInto(
        buf: ByteArray,
        start: Int,
        end: Int,
        depth: Int,
        out: StringBuilder
    ): ProtoParseStats {
        if (depth > 5) return ProtoParseStats(false, 0, 0)
        var pos = start
        var fields = 0
        val indent = "  ".repeat(depth)

        while (pos < end && fields < 250) {
            val tagPair = readVarint(buf, pos, end) ?: return ProtoParseStats(false, pos - start, fields)
            val tag = tagPair.first
            pos = tagPair.second
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 0x07).toInt()
            if (fieldNum <= 0 || fieldNum > 536_870_911) return ProtoParseStats(false, pos - start, fields)

            when (wireType) {
                0 -> {
                    val vPair = readVarint(buf, pos, end) ?: return ProtoParseStats(false, pos - start, fields)
                    pos = vPair.second
                    val v = vPair.first
                    val hint = formatEpochHint(v)
                    out.appendLine("$indent#$fieldNum (varint): $v$hint")
                }
                1 -> {
                    if (pos + 8 > end) return ProtoParseStats(false, pos - start, fields)
                    val val64 = ByteBuffer.wrap(buf, pos, 8).order(ByteOrder.LITTLE_ENDIAN).long
                    val dbl = java.lang.Double.longBitsToDouble(val64)
                    pos += 8
                    out.appendLine("$indent#$fieldNum (fixed64): $val64 (double=$dbl)")
                }
                2 -> {
                    val lenPair = readVarint(buf, pos, end) ?: return ProtoParseStats(false, pos - start, fields)
                    pos = lenPair.second
                    val len = lenPair.first.toInt()
                    if (len < 0 || pos + len > end) return ProtoParseStats(false, pos - start, fields)
                    val slice = buf.copyOfRange(pos, pos + len)
                    pos += len

                    val nestedSb = StringBuilder()
                    val nested = if (len >= 2) parseProtobufInto(slice, 0, len, depth + 1, nestedSb) else ProtoParseStats(false, 0, 0)
                    if (nested.valid && nested.bytesConsumed == len && nested.fieldCount > 0 && !looksMostlyPrintableText(slice)) {
                        out.appendLine("$indent#$fieldNum (message, $len B):")
                        out.append(nestedSb)
                    } else if (looksMostlyPrintableText(slice)) {
                        val str = slice.toString(Charsets.UTF_8).replace("\n", "\\n")
                        out.appendLine("$indent#$fieldNum (string, $len B): \"$str\"")
                    } else {
                        val hex = slice.take(24).joinToString("") { "%02x".format(it) }
                        out.appendLine("$indent#$fieldNum (bytes, $len B): 0x$hex${if (len > 24) "…" else ""}")
                    }
                }
                5 -> {
                    if (pos + 4 > end) return ProtoParseStats(false, pos - start, fields)
                    val val32 = ByteBuffer.wrap(buf, pos, 4).order(ByteOrder.LITTLE_ENDIAN).int
                    val flt = java.lang.Float.intBitsToFloat(val32)
                    pos += 4
                    out.appendLine("$indent#$fieldNum (fixed32): $val32 (float=$flt)")
                }
                else -> return ProtoParseStats(false, pos - start, fields)
            }
            fields++
        }
        return ProtoParseStats(true, pos - start, fields)
    }

    private fun readVarint(buf: ByteArray, start: Int, end: Int): Pair<Long, Int>? {
        var result = 0L
        var shift = 0
        var pos = start
        while (pos < end && shift < 64) {
            val b = buf[pos++].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            if ((b and 0x80) == 0) return result to pos
            shift += 7
        }
        return null
    }

    private fun formatEpochHint(v: Long): String {
        val sec = when (v) {
            in 1_577_836_800L..1_893_456_000L -> v
            in 1_577_836_800_000L..1_893_456_000_000L -> v / 1000L
            else -> return ""
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(sec * 1000L))
        return "  [time ≈ $fmt]"
    }

    private fun detectMediaOrBinarySignature(b: ByteArray): Pair<String, String>? {
        if (b.size >= 24 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte()) {
            val bb = ByteBuffer.wrap(b, 16, 8).order(ByteOrder.BIG_ENDIAN)
            return "PNG Image" to "PNG Image (${bb.int} × ${bb.int} px, ${b.size} B)"
        }
        if (b.size >= 4 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()) {
            return "JPEG Image" to "JPEG Image (${b.size} B)"
        }
        if (b.size >= 12 && b.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "RIFF" && b.copyOfRange(8, 12).toString(Charsets.US_ASCII) == "WEBP") {
            return "WebP Image" to "RIFF WebP Image (${b.size} B)"
        }
        if (b.size >= 10 && b.copyOfRange(0, 3).toString(Charsets.US_ASCII) == "GIF") {
            val w = (b[6].toInt() and 0xFF) or ((b[7].toInt() and 0xFF) shl 8)
            val h = (b[8].toInt() and 0xFF) or ((b[9].toInt() and 0xFF) shl 8)
            return "GIF Image" to "GIF Image ($w × $h px, ${b.size} B)"
        }
        if (b.size >= 8 && b.copyOfRange(0, 4).toString(Charsets.US_ASCII) == "dex\n") {
            val ver = b.copyOfRange(4, 7).toString(Charsets.US_ASCII)
            return "Dalvik DEX" to "Compiled Android DEX v$ver (${b.size} B)"
        }
        if (b.size >= 12 && b.copyOfRange(4, 8).toString(Charsets.US_ASCII) == "ftyp") {
            val brand = b.copyOfRange(8, 12).toString(Charsets.US_ASCII)
            return "ISO Media ($brand)" to "ISO BMFF / MP4 / AVIF container (brand=$brand, ${b.size} B)"
        }
        return null
    }

    private fun extractAxmlAndUtf16Strings(data: ByteArray): List<String> {
        val found = LinkedHashSet<String>()
        val cur = StringBuilder()
        var i = 0
        while (i + 1 < data.size && found.size < 200) {
            val lo = data[i].toInt() and 0xFF
            val hi = data[i + 1].toInt() and 0xFF
            if (hi == 0 && lo in 0x20..0x7E) {
                cur.append(lo.toChar())
                i += 2
            } else {
                if (cur.length >= 3) found.add(cur.toString())
                cur.clear()
                i += 1
            }
        }
        if (cur.length >= 3) found.add(cur.toString())
        return found.toList()
    }

    fun extractPrintableStrings(data: ByteArray): String {
        val found = LinkedHashSet<String>()
        val cur = StringBuilder()
        for (byte in data) {
            val c = byte.toInt() and 0xFF
            if (c in 0x20..0x7E || c == 0x09) {
                cur.append(c.toChar())
            } else {
                if (cur.length >= 4) found.add(cur.toString())
                cur.clear()
                if (found.size >= 500) break
            }
        }
        if (cur.length >= 4 && found.size < 500) found.add(cur.toString())
        return found.joinToString("\n")
    }

    fun formatHexDump(data: ByteArray): String {
        val limit = minOf(data.size, 8192)
        val sb = StringBuilder()
        var offset = 0
        while (offset < limit) {
            sb.append(String.format(Locale.US, "%08X: ", offset))
            val ascii = StringBuilder()
            for (i in 0 until 16) {
                if (offset + i < limit) {
                    val b = data[offset + i].toInt() and 0xFF
                    sb.append(String.format(Locale.US, "%02X ", b))
                    ascii.append(if (b in 0x20..0x7E) b.toChar() else '.')
                } else {
                    sb.append("   ")
                }
                if (i == 7) sb.append(" ")
            }
            sb.append(" |").append(ascii).append("|\n")
            offset += 16
        }
        if (data.size > limit) {
            sb.append("\n… truncated hex preview at $limit / ${data.size} bytes")
        }
        return sb.toString()
    }

    private fun extractPackageFromPath(path: String): String {
        val parts = path.split('/').filter { it.isNotEmpty() }
        return parts.firstOrNull { it.contains('.') && !it.endsWith(".xml") && !it.endsWith(".db") }
            ?: parts.dropLast(1).lastOrNull()
            ?: "system"
    }

    private fun guessHintFromName(name: String, path: String): String {
        val l = name.lowercase(Locale.ROOT)
        return when {
            l.endsWith(".db") || l.endsWith(".sqlite") || l.endsWith(".sqlite3") -> "SQLite"
            l.endsWith(".xml") -> "XML / ABX"
            l.endsWith(".json") -> "JSON"
            l.endsWith(".pb") || l.endsWith(".proto") -> "Protobuf"
            l.endsWith(".0") || l.endsWith(".1") || path.contains("http", true) || path.contains("Cache", false) -> "HTTP Cache"
            l.endsWith(".gz") || l.endsWith(".zlib") -> "Compressed"
            l.endsWith(".png") || l.endsWith(".jpg") || l.endsWith(".webp") -> "Media"
            l.endsWith(".log") || l.endsWith(".txt") -> "Log / Text"
            else -> "Binary Cache"
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }
}

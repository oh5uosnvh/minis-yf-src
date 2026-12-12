package com.openminis.app.skills

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * [YF-plugin-market-spec] Reader for an npm tarball (gzip of a POSIX/ustar tar).
 *
 * The install spec forbids running package scripts and demands hard extraction
 * limits, so this does NOT shell out to tar and does NOT trust the archive:
 *
 *   - entry count  ≤ MAX_ENTRIES (40000)
 *   - total bytes  ≤ MAX_TOTAL_BYTES (128MB, same constants as the zip installer)
 *   - regular files and directories only; symlinks / hardlinks / devices /
 *     FIFOs are rejected outright
 *   - every path rejected if it is absolute, has a `..` / `.` / empty segment,
 *     contains `:`, or has a segment ending in `.` or a space (Windows aliasing)
 *   - duplicate extraction targets (case-insensitive) rejected
 *
 * Output is `List<PluginPackageCore.Entry>` so the existing classifier
 * ([PluginPackageCore.inspect]) runs over the exact same shapes it already
 * understands from GitHub zips (after [PluginPackageCore.stripWrapper] drops the
 * `package/` root npm always adds).
 */
object PluginTar {

    private const val BLOCK = 512

    class TarRejected(message: String) : Exception(message)

    fun readEntries(tarGz: ByteArray): List<PluginPackageCore.Entry> {
        val out = ArrayList<PluginPackageCore.Entry>()
        val seen = HashSet<String>()
        var total = 0L
        var count = 0
        var pendingLongName: String? = null

        var gz: GZIPInputStream? = null
        try {
            gz = GZIPInputStream(ByteArrayInputStream(tarGz))
            val header = ByteArray(BLOCK)
            while (true) {
                if (!readFully(gz, header)) break
                if (isZeroBlock(header)) break

                val size = parseOctal(header, 124, 12)
                val typeflag = header[156].toInt().toChar()

                // GNU long name: the record's data is the name of the next entry.
                if (typeflag == 'L') {
                    pendingLongName = readStringData(gz, size)
                    continue
                }

                var name = readString(header, 0, 100)
                // ustar prefix field (magic "ustar\0" at 257).
                if (header[257].toInt() == 'u'.code) {
                    val prefix = readString(header, 345, 155)
                    if (prefix.isNotEmpty()) name = "$prefix/$name"
                }
                pendingLongName?.let { name = it; pendingLongName = null }

                when (typeflag) {
                    '5' -> {
                        // Directory — nothing to store, but still validate the path.
                        validatePath(name.trimEnd('/'), seen, isDir = true)
                        // Directory data size is normally 0; skip if any.
                        if (size > 0) skipBytes(gz, size)
                        skipPadding(gz, size)
                        continue
                    }
                    '0', '\u0000', '7' -> { /* regular file */ }
                    '1', '2' -> throw TarRejected("压缩包含链接条目（拒绝解包）：$name")
                    else -> throw TarRejected("压缩包含不支持的条目类型($typeflag)（拒绝解包）：$name")
                }

                count += 1
                if (count > PluginPackageCore.MAX_ENTRIES) {
                    throw PluginPackageCore.PackageRejected("压缩包条目超过 ${PluginPackageCore.MAX_ENTRIES}，拒绝解包")
                }
                if (size > PluginPackageCore.MAX_TOTAL_BYTES) {
                    throw PluginPackageCore.PackageRejected("单文件超过 ${PluginPackageCore.MAX_TOTAL_BYTES / 1024 / 1024}MB，拒绝解包")
                }
                total += size
                if (total > PluginPackageCore.MAX_TOTAL_BYTES) {
                    throw PluginPackageCore.PackageRejected("解包后超过 ${PluginPackageCore.MAX_TOTAL_BYTES / 1024 / 1024}MB，拒绝解包")
                }

                validatePath(name, seen, isDir = false)

                val data = ByteArray(size.toInt())
                if (size > 0 && !readFully(gz, data)) {
                    throw TarRejected("压缩包被截断：$name")
                }
                skipPadding(gz, size)
                out.add(PluginPackageCore.Entry(name.replace('\\', '/'), false, data))
            }
        } catch (e: PluginPackageCore.PackageRejected) {
            throw e
        } catch (e: TarRejected) {
            throw e
        } catch (e: EOFException) {
            throw TarRejected("压缩包结构损坏（提前结束）")
        } catch (e: Exception) {
            throw TarRejected("压缩包无法解析：${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { gz?.close() }
        }
        if (out.isEmpty()) throw TarRejected("压缩包是空的")
        return out
    }

    /** Path guards matching the install spec. Records the lowercased target. */
    private fun validatePath(rawName: String, seen: MutableSet<String>, isDir: Boolean) {
        val n = rawName.replace('\\', '/')
        if (n.isBlank()) throw PluginPackageCore.PackageRejected("压缩包包含空路径")
        if (n.startsWith("/")) throw PluginPackageCore.PackageRejected("压缩包包含绝对路径：$n")
        if (n.contains(':')) throw PluginPackageCore.PackageRejected("压缩包路径含冒号：$n")
        if (n.length > 1 && n[1] == ':') throw PluginPackageCore.PackageRejected("压缩包包含 Windows 盘符：$n")
        val segments = n.split('/')
        for (seg in segments) {
            if (seg == "..") throw PluginPackageCore.PackageRejected("压缩包包含路径穿越：$n")
            if (seg == "." || seg.isEmpty()) throw PluginPackageCore.PackageRejected("压缩包路径含空段或 .：$n")
            if (seg.endsWith(".") || seg.endsWith(" ")) {
                throw PluginPackageCore.PackageRejected("压缩包路径段以点或空格结尾：$n")
            }
        }
        val target = (if (isDir) n.trimEnd('/') else n).lowercase()
        if (!seen.add(target)) {
            throw PluginPackageCore.PackageRejected("压缩包包含重复解包目标（忽略大小写）：$n")
        }
    }

    private fun readString(header: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val limit = minOf(offset + length, header.size)
        while (end < limit && header[end].toInt() != 0) end++
        return String(header, offset, end - offset, Charsets.UTF_8)
    }

    private fun parseOctal(header: ByteArray, offset: Int, length: Int): Long {
        // Some tars start the field with spaces; NUL/space terminated.
        var value = 0L
        var any = false
        val limit = minOf(offset + length, header.size)
        for (i in offset until limit) {
            val b = header[i].toInt() and 0xff
            if (b == 0 || b == ' '.code) {
                if (any) break else continue
            }
            val digit = b - '0'.code
            if (digit in 0..7) {
                value = value * 8 + digit
                any = true
            } else {
                // Non-octal: treat as end of the numeric field.
                break
            }
        }
        return value
    }

    private fun isZeroBlock(b: ByteArray): Boolean {
        for (x in b) if (x.toInt() != 0) return false
        return true
    }

    private fun readStringData(gz: InputStream, size: Long): String {
        val data = ByteArray(size.toInt())
        if (size > 0 && !readFully(gz, data)) throw TarRejected("长文件名条目被截断")
        skipPadding(gz, size)
        var end = data.size
        while (end > 0 && data[end - 1].toInt() == 0) end--
        return String(data, 0, end, Charsets.UTF_8)
    }

    private fun readFully(input: InputStream, dest: ByteArray): Boolean {
        var off = 0
        while (off < dest.size) {
            val n = input.read(dest, off, dest.size - off)
            if (n < 0) return false // hit EOF before the buffer was filled
            off += n
        }
        return true
    }

    private fun skipBytes(input: InputStream, size: Long) {
        var remaining = size
        val buf = ByteArray(8192)
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n < 0) return
            remaining -= n
        }
    }

    private fun skipPadding(input: InputStream, size: Long) {
        val pad = ((BLOCK - (size % BLOCK)) % BLOCK).toInt()
        if (pad > 0) skipBytes(input, pad.toLong())
    }
}

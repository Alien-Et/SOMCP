package com.soreverse.mcp.engine

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import kotlin.math.min

class ElfParser(private val data: ByteArray) {
    fun parse(): ElfFile {
        require(
            data.size >= 16 &&
                data[0] == 0x7f.toByte() &&
                data[1] == 'E'.code.toByte() &&
                data[2] == 'L'.code.toByte() &&
                data[3] == 'F'.code.toByte()
        ) {
            "Not an ELF file"
        }
        val bits = if (data[4].toInt() == 2) 64 else 32
        val little = data[5].toInt() != 2
        val r = Reader(data, little)
        val type = r.u16(16)
        val machine = r.u16(18)
        val entry = if (bits == 64) r.u64(24) else r.u32(24)
        val phoff = if (bits == 64) r.u64(32) else r.u32(28)
        val shoff = if (bits == 64) r.u64(40) else r.u32(32)
        val phentsize = r.u16(if (bits == 64) 54 else 42)
        val phnum = r.u16(if (bits == 64) 56 else 44)
        val shentsize = if (bits == 64) r.u16(58) else r.u16(46)
        val shnum = if (bits == 64) r.u16(60) else r.u16(48)
        val shstrndx = if (bits == 64) r.u16(62) else r.u16(50)

        val programHeaders = (0 until phnum).mapNotNull { idx ->
            val off = (phoff + idx.toLong() * phentsize).toInt()
            if (off < 0 || off.toLong() + phentsize > data.size) return@mapNotNull null
            ProgramHeaderInfo(
                type = r.u32(off),
                flags = if (bits == 64) r.u32(off + 4) else r.u32(off + 24),
                offset = if (bits == 64) r.u64(off + 8) else r.u32(off + 4),
                vaddr = if (bits == 64) r.u64(off + 16) else r.u32(off + 8),
                paddr = if (bits == 64) r.u64(off + 24) else r.u32(off + 12),
                filesz = if (bits == 64) r.u64(off + 32) else r.u32(off + 16),
                memsz = if (bits == 64) r.u64(off + 40) else r.u32(off + 20),
                align = if (bits == 64) r.u64(off + 48) else r.u32(off + 28)
            )
        }

        val rawSections = (0 until shnum).map { idx ->
            val off = (shoff + idx.toLong() * shentsize).toInt()
            // 越界时用全零占位，不能过滤掉：下游 sections[sec.link]、
            // rawSections[shstrndx] 全靠这个下标做 1:1 映射，一旦少一个元素，
            // 后面每个节的 link/shstrndx 都会指向错误的节。
            if (off < 0 || off.toLong() + shentsize > data.size) {
                return@map RawSection(0, 0L, 0L, 0L, 0L, 0L, 0, 0, 0L, 0L)
            }
            RawSection(
                nameOffset = r.u32(off).toInt(),
                type = r.u32(off + 4),
                flags = if (bits == 64) r.u64(off + 8) else r.u32(off + 8),
                addr = if (bits == 64) r.u64(off + 16) else r.u32(off + 12),
                offset = if (bits == 64) r.u64(off + 24) else r.u32(off + 16),
                size = if (bits == 64) r.u64(off + 32) else r.u32(off + 20),
                link = if (bits == 64) r.u32(off + 40).toInt() else r.u32(off + 24).toInt(),
                info = if (bits == 64) r.u32(off + 44).toInt() else r.u32(off + 28).toInt(),
                addralign = if (bits == 64) r.u64(off + 48) else r.u32(off + 32),
                entsize = if (bits == 64) r.u64(off + 56) else r.u32(off + 36)
            )
        }
        val shstr = rawSections.getOrNull(shstrndx)?.bytes(data) ?: ByteArray(0)
        val sections = rawSections.map {
            SectionInfo(
                name = cstr(shstr, it.nameOffset),
                type = it.type,
                flags = it.flags,
                addr = it.addr,
                offset = it.offset,
                size = it.size,
                link = it.link,
                info = it.info,
                addralign = it.addralign,
                entsize = it.entsize
            )
        }
        val symbols = mutableListOf<SymbolInfo>()
        val dynSymbols = mutableListOf<SymbolInfo>()
        for ((index, sec) in sections.withIndex()) {
            if (sec.type != 2L && sec.type != 11L) continue
            val strtab = sections.getOrNull(sec.link)?.let { sectionBytes(it) } ?: ByteArray(0)
            val count = if (sec.entsize > 0) (sec.size / sec.entsize).toInt() else 0
            val dest = if (sec.type == 11L) dynSymbols else symbols
            for (i in 0 until count) {
                val off = (sec.offset + i * sec.entsize).toInt()
                // 只判 off 本身不够：64 位符号项要读到 off+24、32 位读到 off+16，
                // 截断的符号表尾部会让 r.u64(off+16) 越过 ByteBuffer 边界。
                val symbolEntryBytes = if (bits == 64) 24 else 16
                if (off < 0 || off.toLong() + symbolEntryBytes > data.size) continue
                val nameOffset: Int
                val info: Int
                val other: Int
                val shndx: Int
                val value: Long
                val size: Long
                if (bits == 64) {
                    nameOffset = r.u32(off).toInt()
                    info = r.u8(off + 4)
                    other = r.u8(off + 5)
                    shndx = r.u16(off + 6)
                    value = r.u64(off + 8)
                    size = r.u64(off + 16)
                } else {
                    nameOffset = r.u32(off).toInt()
                    value = r.u32(off + 4)
                    size = r.u32(off + 8)
                    info = r.u8(off + 12)
                    other = r.u8(off + 13)
                    shndx = r.u16(off + 14)
                }
                val name = cstr(strtab, nameOffset)
                if (name.isEmpty()) continue
                val bind = when (info ushr 4) {
                    0 -> "LOCAL"
                    1 -> "GLOBAL"
                    2 -> "WEAK"
                    else -> "OTHER"
                }
                val typ = when (info and 0xf) {
                    0 -> "NOTYPE"
                    1 -> "OBJECT"
                    2 -> "FUNC"
                    6 -> "TLS"
                    else -> "OTHER"
                }
                val vis = when (other and 0x3) {
                    0 -> "DEFAULT"
                    1 -> "INTERNAL"
                    2 -> "HIDDEN"
                    3 -> "PROTECTED"
                    else -> "DEFAULT"
                }
                dest +=
                    SymbolInfo(
                        name, bind, typ, vis, shndx, value, size, shndx == 0,
                        bind != "LOCAL" && shndx != 0,
                        // 【修复】记下符号在所属符号表里的原始下标，
                        // 供 .gnu.version（versym）按下标平行查表。
                        tableIndex = i
                    )
            }
        }
        val allSymbols = symbols + dynSymbols
        val relocs = mutableListOf<RelocInfo>()
        for (sec in sections) {
            if (sec.type != 9L && sec.type != 4L) continue
            // 重定位里的 st_name 下标是**符号表里的原始下标**，而 symbols/dynSymbols
            // 两个列表在构建时跳过过空名符号，列表下标与表下标并不相等（符号表第 0 项
            // 永远是 STN_UNDEF 空名，所以至少整体偏移一格）。必须按 tableIndex 精确匹配，
            // 不能拿列表下标去 getOrNull，否则每条重定位的符号名都会指到相邻符号上。
            val symtabByIndex = if (sec.link in sections.indices) {
                val linked = sections[sec.link]
                (if (linked.type == 11L) dynSymbols else symbols).associateBy { it.tableIndex }
            } else {
                allSymbols.associateBy { it.tableIndex }
            }
            val count = if (sec.entsize > 0) (sec.size / sec.entsize).toInt() else 0
            for (i in 0 until count) {
                val off = (sec.offset + i * sec.entsize).toInt()
                // 64 位 RELA 条目 24 字节、REL 16 字节；32 位 RELA 12 字节、REL 8 字节。
                // 截断的 .rela 节以前会在这里越界读到 ByteBuffer 之外并抛
                // IndexOutOfBoundsException，现在只跳过读不满的那一条。
                val relocEntryBytes = if (sec.type == 4L) {
                    if (bits == 64) 24 else 12
                } else {
                    if (bits == 64) 16 else 8
                }
                if (off < 0 || off.toLong() + relocEntryBytes > data.size) continue
                val relocOffset: Long
                val info: Long
                val addend: Long
                if (bits == 64) {
                    relocOffset = r.u64(off)
                    info = r.u64(off + 8)
                    addend = if (sec.type == 4L) r.s64(off + 16) else 0L
                } else {
                    relocOffset = r.u32(off)
                    info = r.u32(off + 4)
                    addend = if (sec.type == 4L) r.s32(off + 8).toLong() else 0L
                }
                val symIndex = if (bits == 64) (info ushr 32).toInt() else (info ushr 8).toInt()
                val relocType = if (bits == 64) info and 0xffffffffL else info and 0xff
                relocs +=
                    RelocInfo(
                        sec.name,
                        relocOffset,
                        relocType,
                        symtabByIndex[symIndex]?.name.orEmpty(),
                        addend
                    )
            }
        }
        val strings = mutableListOf<StringInfo>()
        for (sec in sections) {
            if (sec.name !in setOf(".rodata", ".strtab", ".dynstr")) continue
            extractStrings(sectionBytes(sec), sec.offset, sec.name, strings)
        }
        val dynamicEntries = parseDynamicEntries(r, bits, programHeaders, sections)
        return ElfFile(
            data, bits, little, type, machine, entry, sections, symbols, dynSymbols, relocs, strings,
            programHeaders, dynamicEntries
        )
    }

    /** PT_DYNAMIC 优先、SHT_DYNAMIC 节兜底，读到 DT_NULL 或区间结束为止。 */
    private fun parseDynamicEntries(r: Reader, bits: Int, programHeaders: List<ProgramHeaderInfo>, sections: List<SectionInfo>): List<DynamicEntryInfo> {
        val dynamicPhdr = programHeaders.firstOrNull { it.type == 2L }
        val dynamicSection = sections.firstOrNull { it.type == 6L }
        val offset = dynamicPhdr?.offset ?: dynamicSection?.offset
        val size = dynamicPhdr?.filesz ?: dynamicSection?.size
        if (offset == null || size == null || offset < 0 || size <= 0) return emptyList()
        // 区间必须夹到真实文件长度：以前只夹到 Int.MAX_VALUE，一个声称
        // filesz 很大但实际被截断的 PT_DYNAMIC 会让这个循环读到文件尾之外。
        val start = offset.coerceIn(0L, data.size.toLong()).toInt()
        val end = min(start.toLong() + size, data.size.toLong())
            .coerceAtLeast(start.toLong())
            .toInt()
        val entrySize = if (bits == 64) 16 else 8
        val out = mutableListOf<DynamicEntryInfo>()
        var off = start
        while (off + entrySize <= end) {
            val tag = if (bits == 64) r.s64(off) else r.s32(off).toLong()
            val value = if (bits == 64) r.u64(off + 8) else r.u32(off + 4)
            out += DynamicEntryInfo(tag, value)
            if (tag == 0L) break
            off += entrySize
        }
        return out
    }

    private fun sectionBytes(section: SectionInfo): ByteArray {
        if (section.offset < 0 || section.size <= 0) return ByteArray(0)
        // 全部用 Long 运算再落到 Int：section.size.toInt() 对 >2 GiB 的节会变成
        // 负数，min(data.size, start + 负数) 会让 copyOfRange 收到 end < start。
        val start = section.offset.coerceIn(0L, data.size.toLong()).toInt()
        val end = min(start.toLong() + section.size, data.size.toLong()).toInt()
        if (end <= start) return ByteArray(0)
        return data.copyOfRange(start, end)
    }

    private fun extractStrings(bytes: ByteArray, base: Long, section: String, out: MutableList<StringInfo>) {
        var start = 0
        var i = 0
        while (i <= bytes.size) {
            if (i == bytes.size || bytes[i] == 0.toByte()) {
                emitStringCandidate(bytes, start, i, base, section, out)
                start = i + 1
            }
            i++
        }
    }

    private fun emitStringCandidate(bytes: ByteArray, start: Int, end: Int, base: Long, section: String, out: MutableList<StringInfo>) {
        if (end - start < 4) return
        val raw = bytes.copyOfRange(start, end)
        val text = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(raw))
                .toString()
        }.getOrNull() ?: return
        val clean = text.takeWhile {
            it == '\t' || it == '\n' || it == '\r' || !it.isISOControl()
        }.trimEnd()
        if (clean.length < 2) return
        val useful = clean.any {
            it.isLetterOrDigit() ||
                Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN
        }
        val mostlyText =
            clean.count { it == '\t' || it == '\n' || it == '\r' || !it.isISOControl() } >=
                clean.length
        if (useful && mostlyText) {
            out += StringInfo(base + start, clean.take(1024), raw.size, section)
        }
    }

    private fun cstr(bytes: ByteArray, offset: Int): String {
        if (offset < 0 || offset >= bytes.size) return ""
        var end = offset
        while (end < bytes.size && bytes[end] != 0.toByte()) end++
        return bytes.copyOfRange(offset, end).toString(Charsets.UTF_8)
    }

    private data class RawSection(
        val nameOffset: Int,
        val type: Long,
        val flags: Long,
        val addr: Long,
        val offset: Long,
        val size: Long,
        val link: Int,
        val info: Int,
        val addralign: Long,
        val entsize: Long
    ) {
        fun bytes(data: ByteArray): ByteArray {
            if (size <= 0) return ByteArray(0)
            // 同 sectionBytes：Long 运算后再收敛到文件长度，避免 size 溢出成负数。
            val start = offset.coerceIn(0L, data.size.toLong()).toInt()
            val end = min(start.toLong() + size, data.size.toLong()).toInt()
            if (end <= start) return ByteArray(0)
            return data.copyOfRange(start, end)
        }
    }

    private class Reader(private val bytes: ByteArray, little: Boolean) {
        private val order = if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
        fun u8(o: Int): Int = bytes[o].toInt() and 0xff
        fun u16(o: Int): Int = ByteBuffer.wrap(bytes, o, 2).order(order).short.toInt() and 0xffff
        fun u32(o: Int): Long = ByteBuffer.wrap(bytes, o, 4).order(order).int.toLong() and 0xffffffffL
        fun s32(o: Int): Int = ByteBuffer.wrap(bytes, o, 4).order(order).int
        fun u64(o: Int): Long = ByteBuffer.wrap(bytes, o, 8).order(order).long
        fun s64(o: Int): Long = ByteBuffer.wrap(bytes, o, 8).order(order).long
    }
}

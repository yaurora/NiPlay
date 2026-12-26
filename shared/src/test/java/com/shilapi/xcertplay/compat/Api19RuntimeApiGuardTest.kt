package com.shilapi.xcertplay.compat

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.util.jar.JarFile
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Runtime API 19 guard, born from the 2026-11 on-device `Map.getOrDefault` NoSuchMethodError in
 * jmdns: this build ships minSdk 19 with core-library desugaring OFF, so every Java 8+ API
 * reference in code that reaches the head unit only fails on the car. The guard judges the
 * FINAL ARTIFACT, not the compiler's intermediate output.
 *
 * Primary judgment source: the merged dex of the head-unit probe app (:ntda3, hardcoded
 * minSdk 19), whose path the writeApi19RuntimeClasspathManifest Gradle task records together
 * with the packaged jars. A minimal hand-written dex reader walks every code item and
 * attributes each method/field/type reference to its calling class - mere presence in the dex
 * string table is not a violation (kotlin-stdlib's lazy Java 8 facades guarantee presence).
 * This matters because D8 removes exactly what .class scanning cannot stop flagging: the dex
 * contains zero `java/lang/invoke` strings (verified with dexdump on the real mergeDexDebug
 * output), while the compiled classes are full of StringConcatFactory indy from Kotlin string
 * templates.
 *
 * Secondary source-level check: the same rules over the .class constant pools of the runtime
 * jars and this module's own compiled classes, excluding D8-handled machinery
 * (`java/lang/invoke/`, `java/lang/constant/`). It catches references in code the dex walk
 * attributes, with exact class-file locations.
 *
 * Allowed with explicit reasons (a whitelist entry without a reason is a bug):
 * - callers under `kotlin/`: kotlin-stdlib is published by JetBrains as the Android runtime
 *   down to API 19; its Java 8 facades (kotlin.io.path, kotlin.streams, kotlin.time.jdk8, ...)
 *   are lazy-loaded, and any call into them from this codebase attributes to OUR classes,
 *   which are scanned strictly.
 * - the vendor-integration classes in [VENDOR_INTEGRATION_GATED]: they use CompletableFuture /
 *   java.util.function.*, but every caller is wrapped in `vendorIntegration { }` =
 *   `if (SDK_INT >= 24)` (CarPlayController.kt), so the code is never executed on API 19.
 * - [CLASS_FILE_ONLY_ALLOWED] covers classes whose .class files carry java.util.function SAM
 *   descriptors inside lambda bootstrap constants; D8 strips them (the dex walk shows no
 *   function references for those classes).
 *
 * Receiver types matter (all rule sets verified against the android-19 platform jar):
 * `Map`'s default methods do not exist on API 19, but `ConcurrentMap`/`ConcurrentHashMap`/
 * `ConcurrentSkipListMap`.`putIfAbsent` has existed since Java 5 and IS available on API 19,
 * so only that combination is allowed.
 */
class Api19RuntimeApiGuardTest {

    @Test
    fun mergedDexContainsNoApi19MissingCallsOutsideGatedClasses() {
        val dexes = dexFiles()
        val violations = mutableListOf<String>()
        var classesWalked = 0
        var methodRefs = 0
        for (dex in dexes) {
            val refsByCaller = DexParser(dex.readBytes()).refsByCaller()
            classesWalked += refsByCaller.size
            methodRefs += refsByCaller.values.sumOf { it.methods.size }
            for ((caller, refs) in refsByCaller) {
                violations += dexViolations(caller, refs)
            }
        }
        // Vacuity guards: if the walker desynchronizes, counts collapse and these fail first.
        assertTrue("dex walk saw too few classes ($classesWalked)", classesWalked > 7000)
        assertTrue("dex walk collected too few method refs ($methodRefs)", methodRefs > 80_000)
        assertTrue(
            "API 19 dex guard: ${violations.size} forbidden Java 8+ reference(s) in code shipped to the " +
                "head unit. Core-library desugaring is OFF, so each is a future NoSuchMethodError. " +
                "$FIX_HINT. If the class is truly gated on API >= 24, whitelist it WITH a reason.\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun sourceClassesAndJarsContainNoApi19MissingReferencesOutsideGatedClasses() {
        val violations = mutableListOf<String>()
        for (jar in manifestJars()) {
            JarFile(jar).use { jf ->
                for (entry in jf.entries().asSequence()
                    .filter { it.name.endsWith(".class") }
                    .filter { !it.name.startsWith("META-INF/versions/") }
                    .filter { it.name != "module-info.class" }
                ) {
                    violations += classFileViolations(entry.name.removeSuffix(".class"), jf.getInputStream(entry).readBytes())
                        .map { "${jar.name} -> ${entry.name} -> $it" }
                }
            }
        }
        for ((name, bytes) in ownClassEntries()) {
            violations += classFileViolations(name.removeSuffix(".class"), bytes)
                .map { "shared own classes -> $name -> $it" }
        }
        assertTrue(
            "API 19 source-level guard (helper of the dex guard): ${violations.size} forbidden " +
                "reference(s) in .class constant pools.\n" + violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun guardSeesTheRealInputs() {
        val entries = manifestEntries()
        assertTrue(
            "manifest does not declare its build mode: $entries",
            entries.any { it.first == MODE_PREFIX && it.second in setOf(HEAD_UNIT_MODE, MODERN_MODE) },
        )
        val jars = manifestJars()
        assertTrue(
            "runtime classpath manifest is missing expected jars or still ships jmdns: ${jars.map { it.name }}",
            jars.any { it.name.startsWith("bcprov") } &&
                jars.none { it.name.startsWith("jmdns") } &&
                jars.size >= 2,
        )
        assertTrue("no own classes scanned (anchor: ${ownClassesAnchor()})", ownClassEntries().size > 100)
        val refs = DexParser(dexFiles().first().readBytes()).refsByCaller()
        assertTrue("dex walk saw too few classes (${refs.size})", refs.size > 7000)
        assertTrue(
            "dex walk collected too few method refs (${refs.values.sumOf { it.methods.size }})",
            refs.values.sumOf { it.methods.size } > 80_000,
        )
    }

    /** Positive control for the .class scanner: it must flag a class that really uses a Java 8 API. */
    @Test
    fun classFileScannerFlagsAKnownJava8OnlyClass() {
        val jdkOptional = requireNotNull(
            javaClass.classLoader.getResourceAsStream("java/util/Optional.class"),
        ) { "java/util/Optional.class not readable from the test JVM" }.readBytes()
        assertTrue(
            "class-file scanner failed its positive control on java/util/Optional",
            classFileViolations("java/util/Optional", jdkOptional).isNotEmpty(),
        )
    }

    /**
     * Positive control for the dex walker + rule engine: kotlin/collections/jdk8 really calls
     * Map.getOrDefault in the merged dex. If this stops flagging, the walk or the rules were
     * relaxed into vacuity.
     */
    @Test
    fun dexWalkerFlagsAKnownJava8CallSite() {
        val found = dexFiles().asSequence()
            .map { DexParser(it.readBytes()).refsByCaller()["kotlin/collections/jdk8/CollectionsJDK8Kt"] }
            .filterNotNull()
            .firstOrNull()
        assertTrue(
            "dex walker failed its positive control (kotlin jdk8 facade Map.getOrDefault not seen)",
            found != null && ("java/util/Map" to "getOrDefault") in found.methods,
        )
    }

    // ---------------------------------------------------------------- dex judgment

    private fun dexViolations(caller: String, refs: DexParser.DexRefs): List<String> {
        val out = mutableListOf<String>()
        for ((owner, name) in refs.methods) {
            if (methodViolation(owner, name) == null) continue
            if (allowance(caller, "$owner.$name") != null) continue
            out += "dex: $caller -> $owner.$name ($FIX_HINT)"
        }
        for (t in refs.types) {
            if (!t.startsWithAny(FORBIDDEN_TYPE_PREFIXES)) continue
            if (allowance(caller, t) != null) continue
            out += "dex: $caller -> type $t ($FIX_HINT)"
        }
        if (refs.invokeCustom > 0) {
            out += "dex: $caller -> ${refs.invokeCustom} invoke-custom site(s) (D8 dex 035 output must not contain them)"
        }
        return out
    }

    // ---------------------------------------------------------------- source-level (.class) judgment

    private fun classFileViolations(caller: String, bytes: ByteArray): List<String> {
        val pool = ConstantPool.of(bytes)
        val hits = mutableSetOf<String>()
        for ((owner, name) in pool.refs) {
            if (methodViolation(owner, name) == null) continue
            if (allowance(caller, "$owner.$name") != null) continue
            hits += "$owner.$name (method call)"
        }
        for (s in pool.strings) {
            if (s.startsWith("java/lang/invoke/") || s.startsWith("java/lang/constant/")) continue
            if (!s.startsWithAny(FORBIDDEN_TYPE_PREFIXES)) continue
            if (allowance(caller, s) != null) continue
            hits += "$s (type reference)"
        }
        return hits.toList()
    }

    // ---------------------------------------------------------------- guard inputs

    private fun dexFiles(): List<File> {
        val entries = manifestEntries()
        val dexes = entries.filter { it.first == "dex" }.map { File(it.second) }
        // A modern DiPlay build cannot build :ntda3 (minSdk 19 vs 24), so no dex is recorded and the
        // dex-level checks have nothing to judge. A manifest that says head-unit, however, must
        // carry the merged dex: a skipped dex check that reports success is the failure this guard
        // exists to prevent.
        val mode = entries.firstOrNull { it.first == MODE_PREFIX }?.second
        assertTrue(
            "this manifest records no build mode; regenerate it with " +
                ":shared:writeApi19RuntimeClasspathManifest",
            mode != null,
        )
        assertTrue(
            "manifest records a head-unit build but no merged dex; the API 19 guard would skip " +
                "the artifact it exists to judge",
            mode != HEAD_UNIT_MODE || dexes.isNotEmpty(),
        )
        for (dex in dexes) {
            assertTrue("manifest records a dex that is not a file: $dex", dex.isFile)
        }
        assumeTrue("no dex inputs in this build (not a head-unit build)", dexes.isNotEmpty())
        return dexes
    }

    private fun manifestEntries(): List<Pair<String, String>> {
        val fromGradle = System.getProperty(MANIFEST_PROPERTY)
        val manifest = if (fromGradle != null) {
            File(fromGradle)
        } else {
            // IDE runs: Gradle unit tests run with the module dir as working directory.
            File("build/api19-runtime-guard/guard-inputs.txt")
        }
        assertTrue(
            "guard inputs manifest $manifest is missing; run via :shared:testDebugUnitTest so " +
                "writeApi19RuntimeClasspathManifest executes",
            manifest.isFile,
        )
        return manifest.readLines()
            .filter { it.isNotBlank() }
            .map { it.substringBefore(' ') to it.substringAfter(' ') }
    }

    private fun manifestJars(): List<File> = manifestEntries()
        .filter { it.first == "jar" }
        .map { (_, path) ->
            val file = File(path)
            assertTrue(
                "guard inputs manifest entry is not a plain jar: $path. If shared gained an AAR or " +
                    "project dependency, extend this guard to unpack its classes.jar first.",
                file.isFile && file.name.endsWith(".jar"),
            )
            file
        }
        .filterNot { it.name.startsWith("kotlin-stdlib") } // trusted, see class KDoc

    private fun ownClassEntries(): List<Pair<String, ByteArray>> {
        val anchor = ownClassesAnchor()
        return if (anchor.isDirectory) {
            anchor.walkTopDown().filter { it.isFile && it.name.endsWith(".class") }
                .map { it.relativeTo(anchor).path.replace(File.separatorChar, '/') to it.readBytes() }
                .toList()
        } else {
            JarFile(anchor).use { jar ->
                jar.entries().asSequence()
                    .filter { it.name.endsWith(".class") }
                    .filter { !it.name.startsWith("META-INF/versions/") }
                    .map { it.name to jar.getInputStream(it).readBytes() }
                    .toList()
            }
        }
    }

    private fun ownClassesAnchor(): File =
        File(Base64Compat::class.java.protectionDomain.codeSource.location.toURI())

    // ---------------------------------------------------------------- shared rule engine

    private fun methodViolation(owner: String, name: String): String? = when {
        owner in MAP_FAMILY && name in MAP_JAVA8_METHODS &&
            !(name == "putIfAbsent" && owner in CONCURRENT_MAPS) -> "$owner.$name"
        owner in COLLECTION_FAMILY && name in COLLECTION_JAVA8_METHODS -> "$owner.$name"
        "$owner.$name" in FORBIDDEN_CALLS -> "$owner.$name"
        owner.startsWithAny(FORBIDDEN_TYPE_PREFIXES) -> "$owner.$name"
        else -> null
    }

    /** Returns the documented reason when a caller may reference the symbol, else null. */
    private fun allowance(caller: String, symbol: String): String? {
        if (caller.startsWith("kotlin/")) {
            return "kotlin-stdlib facade, shipped by JetBrains for Android API 19+, lazy-loaded"
        }
        if (isVendorIntegrationGated(caller) &&
            (symbol.startsWithAny(VENDOR_INTEGRATION_ALLOWED_SYMBOLS))
        ) {
            return "gated by vendorIntegration (SDK_INT >= 24, CarPlayController.kt); unreachable on API 19"
        }
        for ((prefix, symbols, reason) in CLASS_FILE_ONLY_ALLOWED) {
            val ownerMatch = caller == prefix || caller.startsWith("$prefix\$")
            if (ownerMatch && symbol.startsWithAny(symbols)) return reason
        }
        return null
    }

    private fun isVendorIntegrationGated(caller: String): Boolean =
        VENDOR_INTEGRATION_GATED.any { caller == it || caller.startsWith("$it\$") }

    private fun String.startsWithAny(prefixes: Collection<String>): Boolean =
        prefixes.any { startsWith(it) }

    // ---------------------------------------------------------------- class-file constant pool reader

    /** Minimal class-file constant-pool reader (same technique as the original jmdns guard). */
    private class ConstantPool(bytes: ByteArray) {
        val refs: List<Pair<String, String>>
        val strings: Collection<String>

        init {
            val input = DataInputStream(ByteArrayInputStream(bytes))
            require(input.readInt() == 0xCAFEBABE.toInt())
            input.readUnsignedShort()
            input.readUnsignedShort()
            val constantPoolCount = input.readUnsignedShort()
            val utf8 = mutableMapOf<Int, String>()
            val classes = mutableMapOf<Int, Int>()
            val namesAndTypes = mutableMapOf<Int, Pair<Int, Int>>()
            val refIndexes = mutableListOf<Pair<Int, Int>>()
            var index = 1
            while (index < constantPoolCount) {
                when (input.readUnsignedByte()) {
                    1 -> utf8[index] = input.readUTF()
                    3, 4 -> input.readInt()
                    5, 6 -> {
                        input.readLong()
                        index++
                    }
                    7 -> classes[index] = input.readUnsignedShort()
                    8, 16, 19, 20 -> input.readUnsignedShort()
                    9, 17, 18 -> {
                        input.readUnsignedShort()
                        input.readUnsignedShort()
                    }
                    10, 11 -> refIndexes += input.readUnsignedShort() to input.readUnsignedShort()
                    12 -> namesAndTypes[index] = input.readUnsignedShort() to input.readUnsignedShort()
                    15 -> {
                        input.readUnsignedByte()
                        input.readUnsignedShort()
                    }
                    else -> error("Unknown class constant pool tag")
                }
                index++
            }
            refs = refIndexes.mapNotNull { (classIndex, nameAndTypeIndex) ->
                val owner = utf8[classes.getValue(classIndex)] ?: return@mapNotNull null
                val name = utf8[namesAndTypes.getValue(nameAndTypeIndex).first] ?: return@mapNotNull null
                owner to name
            }
            strings = utf8.values
        }

        companion object {
            fun of(bytes: ByteArray) = ConstantPool(bytes)
        }
    }

    // ---------------------------------------------------------------- minimal dex reader

    /**
     * Hand-written DEX (version 035) reader: header, string/type/field/method id tables, and a
     * code-item walker that attributes every method/field/type index reference to the calling
     * class. Instruction lengths follow the Dalvik opcode table; nop-payload (packed/sparse
     * switch, fill-array-data) alignment is handled explicitly. Validated against `dexdump -d`
     * output on the real merged dex, including the tricky families (23x two-unit forms, 51i
     * const-wide, try-handler padding, invoke-range at 0x74-0x78).
     */
    private class DexParser(private val d: ByteArray) {

        class DexRefs {
            val methods = mutableSetOf<Pair<String, String>>()
            val fields = mutableSetOf<Pair<String, String>>()
            val types = mutableSetOf<String>()
            var invokeCustom = 0
        }

        private val strings: List<String>
        private val types: List<String>
        private val fieldIds: List<IntArray>
        private val methodIds: List<IntArray>

        init {
            require(d.size >= 0x70 && d[0] == 'd'.code.toByte() && d[1] == 'e'.code.toByte() &&
                d[2] == 'x'.code.toByte()) { "not a dex file" }
            strings = buildList {
                var p = u4(STRING_IDS_OFF).toInt()
                repeat(u4(STRING_IDS_SIZE).toInt()) {
                    add(readMutf8(u4(p).toInt()))
                    p += 4
                }
            }
            types = List(u4(TYPE_IDS_SIZE).toInt()) { idx ->
                val descriptor = strings[u4(u4(TYPE_IDS_OFF).toInt() + 4 * idx).toInt()]
                descriptor.removePrefix("L").removeSuffix(";")
            }
            fieldIds = readIdTable(FIELD_IDS_SIZE, FIELD_IDS_OFF)
            methodIds = readIdTable(METHOD_IDS_SIZE, METHOD_IDS_OFF)
        }

        fun refsByCaller(): Map<String, DexRefs> {
            val result = mutableMapOf<String, DexRefs>()
            val classDefsSize = u4(CLASS_DEFS_SIZE).toInt()
            val classDefsOff = u4(CLASS_DEFS_OFF).toInt()
            for (i in 0 until classDefsSize) {
                val defOff = classDefsOff + 32 * i
                val caller = types[u4(defOff).toInt()]
                val classDataOff = u4(defOff + 24).toInt()
                val refs = DexRefs()
                if (classDataOff != 0) {
                    var p = classDataOff
                    var r = uleb(p); val staticFields = r.first; p = r.second
                    r = uleb(p); val instanceFields = r.first; p = r.second
                    r = uleb(p); val directMethods = r.first; p = r.second
                    r = uleb(p); val virtualMethods = r.first; p = r.second
                    repeat(staticFields + instanceFields) {
                        p = uleb(p).second
                        p = uleb(p).second
                    }
                    repeat(directMethods + virtualMethods) {
                        p = uleb(p).second // method_idx_diff
                        p = uleb(p).second // access_flags
                        r = uleb(p); val codeOff = r.first; p = r.second
                        if (codeOff != 0) walkCode(codeOff, refs)
                    }
                }
                result[caller] = refs
            }
            return result
        }

        private fun walkCode(codeOff: Int, refs: DexRefs) {
            val insnsUnits = u4(codeOff + 12).toInt()
            var off = codeOff + 16
            val end = off + insnsUnits * 2
            while (off < end) {
                val unit0 = unit(off)
                val op = unit0 and 0xff
                if (op == 0x00) {
                    when (unit0) {
                        0x0100 -> { // packed-switch-payload
                            off += (4 + unit(off + 2) * 2) * 2
                            continue
                        }
                        0x0200 -> { // sparse-switch-payload
                            off += (2 + unit(off + 2) * 4) * 2
                            continue
                        }
                        0x0300 -> { // fill-array-data-payload
                            val width = unit(off + 2)
                            val size = u4(off + 4)
                            off += (4 + ((size * width + 1) / 2).toInt()) * 2
                            continue
                        }
                    }
                }
                val length = OPCODE_LENGTHS[op]
                check(length > 0) { "unknown dex opcode %#02x at %#x".format(op, off) }
                when {
                    op in 0x6e..0x78 && op != 0x73 -> {
                        val id = methodIds[unit(off + 2)]
                        refs.methods += types[id[0]] to strings[id[2]]
                    }
                    op == 0x73 -> refs.invokeCustom++
                    op in 0x52..0x6d -> {
                        val id = fieldIds[unit(off + 2)]
                        refs.fields += types[id[0]] to strings[id[2]]
                    }
                    op == 0x1c || op == 0x1f || op == 0x20 || op == 0x22 ||
                        op == 0x23 || op == 0x24 || op == 0x25 -> {
                        refs.types += types[unit(off + 2)]
                    }
                }
                off += length * 2
            }
        }

        private fun readIdTable(sizeOff: Int, tableOff: Int): List<IntArray> =
            List(u4(sizeOff).toInt()) { i ->
                val base = u4(tableOff).toInt() + 8 * i
                intArrayOf(unit(base), unit(base + 2), unit(base + 4))
            }

        private fun readMutf8(off0: Int): String {
            var p = uleb(off0).second
            val sb = StringBuilder()
            while (true) {
                val b = d[p].toInt() and 0xff
                if (b == 0x00) break
                p++
                when {
                    b < 0x80 -> sb.append(b.toChar())
                    b and 0xe0 == 0xc0 -> {
                        val b2 = d[p].toInt() and 0xff
                        p++
                        sb.append(((b and 0x1f) shl 6 or (b2 and 0x3f)).toChar())
                    }
                    b and 0xf0 == 0xe0 -> {
                        val b2 = d[p].toInt() and 0xff
                        p++
                        val b3 = d[p].toInt() and 0xff
                        p++
                        sb.append(((b and 0x0f) shl 12 or (b2 and 0x3f) shl 6 or (b3 and 0x3f)).toChar())
                    }
                    else -> sb.append('\ufffd') // 6-byte surrogate pairs never appear in rule names
                }
            }
            return sb.toString()
        }

        private fun u4(off: Int): Long =
            ((d[off].toInt() and 0xff).toLong()) or
                ((d[off + 1].toInt() and 0xff).toLong() shl 8) or
                ((d[off + 2].toInt() and 0xff).toLong() shl 16) or
                ((d[off + 3].toInt() and 0xff).toLong() shl 24)

        private fun unit(off: Int): Int =
            (d[off].toInt() and 0xff) or ((d[off + 1].toInt() and 0xff) shl 8)

        private fun uleb(off0: Int): Pair<Int, Int> {
            var result = 0
            var shift = 0
            var p = off0
            while (true) {
                val b = d[p].toInt() and 0xff
                p++
                result = result or ((b and 0x7f) shl shift)
                if (b and 0x80 == 0) break
                shift += 7
            }
            return result to p
        }

        private companion object {
            const val STRING_IDS_SIZE = 0x38
            const val STRING_IDS_OFF = 0x3C
            const val TYPE_IDS_SIZE = 0x40
            const val TYPE_IDS_OFF = 0x44
            const val FIELD_IDS_SIZE = 0x50
            const val FIELD_IDS_OFF = 0x54
            const val METHOD_IDS_SIZE = 0x58
            const val METHOD_IDS_OFF = 0x5C
            const val CLASS_DEFS_SIZE = 0x60
            const val CLASS_DEFS_OFF = 0x64

            /** Dalvik opcode -> instruction length in 16-bit code units; 0 = unknown (fails loudly). */
            val OPCODE_LENGTHS = IntArray(256).also { t ->
                // 10x/12x/11n/11x/10t one-unit forms
                for (op in intArrayOf(0x00, 0x01, 0x04, 0x07, 0x1d, 0x1e, 0x21, 0x27, 0x28)) t[op] = 1
                for (op in 0x0a..0x12) t[op] = 1 // move-result/const-4/return/throw (11x/12x/11n)
                for (op in 0x3e..0x43) t[op] = 1 // unused
                for (op in 0x79..0x8f) t[op] = 1 // unused + unop 12x
                for (op in 0xb0..0xcf) t[op] = 1 // binop/2addr 12x
                for (op in 0xe3..0xf9) t[op] = 1 // unused
                // two-unit forms: 20t/22x/21t/21s/21h/21c/22s/22t/22c/23x
                for (op in intArrayOf(0x02, 0x05, 0x08, 0x13, 0x15, 0x16, 0x19, 0x1a, 0x1c,
                    0x1f, 0x20, 0x22, 0x23, 0x29, 0x32, 0x33, 0x34, 0x35, 0x36, 0x37)) t[op] = 2
                for (op in 0x2d..0x31) t[op] = 2 // cmp* 23x
                for (op in 0x38..0x3d) t[op] = 2 // if-testz 21t
                for (op in 0x44..0x51) t[op] = 2 // aget/aput 23x
                for (op in 0x52..0x6d) t[op] = 2 // iget/iput 22c, sget/sput 21c
                for (op in 0x90..0xaf) t[op] = 2 // binop 23x
                for (op in 0xd0..0xe2) t[op] = 2 // binop/lit16 22s, binop/lit8 22b
                for (op in intArrayOf(0xfe, 0xff)) t[op] = 2
                // three-unit forms: 30t/31i/31t/31c/32x/35c/3rc
                for (op in intArrayOf(0x03, 0x06, 0x09, 0x14, 0x17, 0x1b, 0x24, 0x25, 0x26,
                    0x2a, 0x2b, 0x2c)) t[op] = 3
                for (op in 0x6e..0x78) t[op] = 3 // invoke 35c/3rc (0x73 custom, 0x74 virtual/range)
                // five-unit forms: 51l
                for (op in intArrayOf(0x18, 0xfa, 0xfb, 0xfc, 0xfd)) t[op] = 5
            }
        }
    }

    companion object {
        private const val MANIFEST_PROPERTY = "xcertplay.api19.guardInputs"
        private const val MODE_PREFIX = "mode"
        private const val HEAD_UNIT_MODE = "head-unit"
        private const val MODERN_MODE = "modern"
        private const val FIX_HINT =
            "fix: downgrade the library, use a Java 7 API, or a compat shim (Base64Compat)"

        /** Verified lazily gated behind vendorIntegration (SDK_INT >= 24) in CarPlayController.kt. */
        private val VENDOR_INTEGRATION_GATED = listOf(
            "com/shilapi/xcertplay/hud/BydAmbientLightClient",
            "com/shilapi/xcertplay/hud/BydCarMusicRhythm",
            "com/shilapi/xcertplay/hud/BydCallPopupLease",
            "com/shilapi/xcertplay/media/AmbientLampSession",
            "com/shilapi/xcertplay/media/AmbientMusicController",
        )
        private val VENDOR_INTEGRATION_ALLOWED_SYMBOLS = listOf(
            "java/util/concurrent/CompletableFuture",
            "java/util/function/",
        )

        /**
         * .class-only allowances: references that live in lambda bootstrap descriptors and are
         * provably absent from the merged dex (D8 desugars the indy away).
         */
        private val CLASS_FILE_ONLY_ALLOWED = listOf(
            Triple(
                "com/shilapi/xcertplay/hud/BydCallPopupTool",
                listOf("java/util/function/"),
                "java.util.function SAM lambda descriptors only; dex walk shows no function references",
            ),
        )

        private val CONCURRENT_MAPS = setOf(
            "java/util/concurrent/ConcurrentMap",
            "java/util/concurrent/ConcurrentHashMap",
            "java/util/concurrent/ConcurrentNavigableMap",
            "java/util/concurrent/ConcurrentSkipListMap",
        )
        private val MAP_FAMILY = CONCURRENT_MAPS + setOf(
            "java/util/Map",
            "java/util/AbstractMap",
            "java/util/HashMap",
            "java/util/LinkedHashMap",
            "java/util/TreeMap",
            "java/util/EnumMap",
            "java/util/WeakHashMap",
            "java/util/IdentityHashMap",
            "java/util/Hashtable",
            "java/util/Properties",
            "java/util/SortedMap",
            "java/util/NavigableMap",
        )
        private val MAP_JAVA8_METHODS = setOf(
            "getOrDefault", "putIfAbsent", "compute", "computeIfAbsent", "computeIfPresent",
            "merge", "replaceAll", "forEach",
        )
        private val COLLECTION_FAMILY = setOf(
            "java/util/Collection",
            "java/util/List",
            "java/util/Set",
            "java/util/SortedSet",
            "java/util/NavigableSet",
            "java/util/Queue",
            "java/util/Deque",
            "java/util/AbstractCollection",
            "java/util/ArrayList",
            "java/util/LinkedList",
            "java/util/HashSet",
            "java/util/TreeSet",
            "java/util/LinkedHashSet",
            "java/util/ArrayDeque",
            "java/util/Vector",
            "java/util/Stack",
        )
        private val COLLECTION_JAVA8_METHODS = setOf(
            "removeIf", "stream", "parallelStream", "spliterator", "forEach",
        )
        private val FORBIDDEN_CALLS = setOf(
            "java/lang/Math.floorDiv",
            "java/lang/Math.floorMod",
            "java/lang/String.join",
            "java/lang/String.chars",
            "java/lang/String.codePoints",
            "java/util/List.of",
            "java/util/List.copyOf",
            "java/util/List.sort",
            "java/util/List.replaceAll",
            "java/util/Set.of",
            "java/util/Set.copyOf",
            "java/util/Map.of",
            "java/util/Map.entry",
            "java/util/Map.copyOf",
            "java/util/Comparator.comparing",
            "java/util/Comparator.comparingInt",
            "java/util/Comparator.comparingLong",
            "java/util/Comparator.comparingDouble",
            "java/util/Comparator.thenComparing",
            "java/util/Comparator.thenComparingInt",
            "java/util/Comparator.thenComparingLong",
            "java/util/Comparator.thenComparingDouble",
            "java/util/Comparator.naturalOrder",
            "java/util/Comparator.reverseOrder",
            "java/util/Comparator.nullsFirst",
            "java/util/Comparator.nullsLast",
            "java/util/Comparator.reversed",
            "java/util/Arrays.stream",
            "java/util/Arrays.parallelStream",
            "java/util/Arrays.setAll",
            "java/util/Arrays.parallelSetAll",
            "java/util/Arrays.parallelPrefix",
            "java/lang/Iterable.forEach",
            "java/util/Iterator.forEachRemaining",
            "java/lang/ThreadLocal.withInitial",
            "java/util/Objects.requireNonNullElse",
            "java/util/Objects.requireNonNullElseGet",
        )
        private val FORBIDDEN_TYPE_PREFIXES = listOf(
            "java/util/Optional",
            "java/util/function/",
            "java/util/stream/",
            "java/util/Spliterator",
            "java/time/",
            "java/nio/file/",
            "java/util/concurrent/CompletableFuture",
            "java/util/concurrent/ForkJoinPool",
            "java/util/concurrent/ThreadLocalRandom",
            "java/util/concurrent/atomic/LongAdder",
            "java/util/concurrent/atomic/LongAccumulator",
            "java/util/concurrent/atomic/DoubleAdder",
            "java/util/concurrent/atomic/DoubleAccumulator",
            "java/util/Base64",
            "java/util/StringJoiner",
        )
    }
}

package com.patchself.codexmacro.audio.asr

import java.io.File
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

/** Only a fixed public model can be installed. No user audio is written or uploaded. */
internal class XasrModelStore(private val root: File, private val archiveUrl: URL = URL(url)) {
    companion object {
        const val version = "sherpa-onnx-x-asr-480ms-streaming-zipformer-transducer-zh-en-punct-int8-2026-06-05"
        const val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$version.tar.bz2"
        const val sha256 = "fa5f63d618e5a01526e275a358bb7772e403f84808a4769fba52cffd8160bf74"
        // The upstream archive is ~128 MiB. Bound compressed and expanded bytes.
        private const val maxArchive = 145L * 1024 * 1024
        private const val maxExpanded = 210L * 1024 * 1024
        private const val minimumFree = 400L * 1024 * 1024
        // Independently read from the official archive after validating its published SHA-256.
        private val hashes = mapOf(
            "encoder.int8.onnx" to "908596dcc137a73b95be908ca55e88caa1b3dbbe8027c171615f4b0609c5eb1e",
            "decoder.onnx" to "a1cbc9eac2d5e3fb6617a218c67ad6daaa7f4e0fd225f08b2c22ab0413c8c257",
            "joiner.int8.onnx" to "aedb7fa697b2ab43f20499826fff7c997eea7d67db77be97769aeeeb726e63b3",
            "tokens.txt" to "b818a60878b9aae978cbb8ad594acbd403d76d1af2e31ef4197c84e2dbdba27c",
        )
        private val required = hashes.keys
        private const val receipt = ".verified"
        internal fun digest(file: File): String = file.inputStream().buffered().use {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = it.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
            md.digest().joinToString("") { b -> "%02x".format(b.toInt() and 255) }
        }

        private fun copyBounded(input: InputStream, output: File, maximum: Long,
            cancelled: () -> Boolean, progress: (Long) -> Unit): Long {
            var total = 0L
            output.outputStream().buffered().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    if (cancelled()) throw CancellationException()
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    check(total <= maximum) { "Model data exceeds its allowed size" }
                    out.write(buf, 0, n)
                    progress(total)
                }
            }
            return total
        }
    }

    private val directory = File(root, version)

    /** Verify installed bytes before opening native code; marker itself is in private app storage. */
    fun verifiedDirectory(): File? = runCatching {
        check(File(directory, receipt).readText() == sha256)
        for ((name, hash) in hashes) {
            val file = File(directory, name)
            check(file.isFile && digest(file) == hash)
        }
        directory
    }.getOrNull()

    /** Call on one background owner, only following explicit download. */
    @Synchronized
    fun install(cancelled: () -> Boolean, progress: (Long, Long) -> Unit): File {
        verifiedDirectory()?.let { return it }
        check(root.mkdirs() || root.isDirectory) { "Cannot create model storage" }
        check(root.usableSpace >= minimumFree) { "Not enough storage for model installation" }
        val scratch = File(root, ".$version-install")
        check(!scratch.exists() || scratch.deleteRecursively()) { "Cannot clear incomplete download" }
        check(scratch.mkdirs())
        val archive = File(scratch, "model.tar.bz2")
        val extracted = File(scratch, "verified")
        check(extracted.mkdir())
        try {
            val connection = archiveUrl.openConnection()
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.getInputStream().buffered().use { input ->
                val advertised = connection.contentLengthLong
                check(advertised < 0 || advertised in 1..maxArchive)
                copyBounded(input, archive, maxArchive, cancelled) { progress(it, advertised) }
            }
            if (cancelled()) throw CancellationException()
            check(digest(archive) == sha256) { "Model checksum verification failed" }
            extractVerified(archive, extracted, cancelled)
            if (cancelled()) throw CancellationException()
            for ((name, hash) in hashes)
                check(digest(File(extracted, name)) == hash) { "Extracted model checksum mismatch" }
            File(extracted, receipt).writeText(sha256)
            check(!directory.exists() || directory.deleteRecursively()) { "Cannot replace incomplete model" }
            check(extracted.renameTo(directory)) { "Cannot publish verified model" }
            return directory
        } finally {
            scratch.deleteRecursively()
        }
    }

    private fun extractVerified(archive: File, dest: File, cancelled: () -> Boolean) {
        val found = mutableSetOf<String>()
        var total = 0L
        var entries = 0
        TarArchiveInputStream(BZip2CompressorInputStream(archive.inputStream().buffered())).use { tar ->
            while (true) {
                if (cancelled()) throw CancellationException()
                val entry = tar.nextEntry ?: break
                check(++entries <= 128 && entry.size >= 0 && entry.size <= maxExpanded)
                val name = entry.name.removePrefix("./").trimEnd('/')
                // No path is ever taken from the archive to create a local filename.
                check(!name.startsWith("/") && name.split('/').none { it == ".." } &&
                    !entry.isSymbolicLink && !entry.isLink)
                total += entry.size
                check(total <= maxExpanded)
                val leaf = name.substringAfterLast('/')
                if (entry.isFile && name == "$version/$leaf" && leaf in required) {
                    check(found.add(leaf)) { "Duplicate required model file" }
                    check(copyBounded(tar, File(dest, leaf), entry.size, cancelled) {} == entry.size)
                }
            }
        }
        check(found == required) { "Incomplete verified model archive" }
    }
}

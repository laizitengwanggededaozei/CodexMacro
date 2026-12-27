package com.patchself.codexmacro.audio.asr

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class XasrModelStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun receiptMustMatchAllInstalledFileHashes() {
        val storage = tmp.newFolder()
        val store = XasrModelStore(storage)
        assertNull(store.verifiedDirectory())
        val dir = File(storage, XasrModelStore.version).apply { mkdir() }
        val names = listOf("encoder.int8.onnx", "decoder.onnx", "joiner.int8.onnx", "tokens.txt")
        // Synthetic receipts exercise local integrity, not native inference or actual model authenticity.
        names.forEach { File(dir, it).writeText(it) }
        assertNull(store.verifiedDirectory())
        File(dir, ".verified").writeText(XasrModelStore.sha256)
        assertNull("A correct receipt cannot authorize synthetic model bytes", store.verifiedDirectory())
    }

    @Test fun fixedModelDigestAndBackendDefault() {
        val file = tmp.newFile().apply { writeText("abc") }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", XasrModelStore.digest(file))
        assertEquals(VoiceBackend.NativeCodex, VoiceBackend.restore(null))
        assertEquals(VoiceBackend.NativeCodex, VoiceBackend.restore("unknown"))
        assertEquals(VoiceBackend.XasrLocal, VoiceBackend.restore("XasrLocal"))
    }
}

package com.sixgod.localai

import com.sixgod.localai.data.AttachmentExtractor
import com.sixgod.localai.network.OpenWebUiClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteBFeaturesTest {

    @Test
    fun openWebUiNormalizeOriginStripsApiAndV1Suffixes() {
        assertEquals("https://demo.example.com", OpenWebUiClient.normalizeOrigin("https://demo.example.com/v1/"))
        assertEquals("https://demo.example.com", OpenWebUiClient.normalizeOrigin("https://demo.example.com/ollama/v1"))
        assertEquals("http://192.168.1.100:3000", OpenWebUiClient.normalizeOrigin("http://192.168.1.100:3000/api"))
        assertEquals("https://demo.example.com", OpenWebUiClient.normalizeOrigin("demo.example.com"))
    }

    @Test
    fun openWebUiParseServerToolBlocksExtractsToolTracesCleanly() {
        val raw = """<details type="tool_calls" done="true" id="c1" name="root_ops_run_shell" arguments="{&quot;command&quot;:&quot;uname -r&quot;}" result="6.8.0-155-generic"><summary>Tool Executed</summary></details>

内核版本是 6.8.0-155-generic。"""
        val (clean, traces) = OpenWebUiClient.parseServerToolBlocks(raw, "东京 Root Agent")
        assertEquals("内核版本是 6.8.0-155-generic。", clean)
        assertEquals(1, traces.size)
        assertEquals("root_ops_run_shell", traces[0].toolName)
        assertEquals("""{"command":"uname -r"}""", traces[0].argumentsJson)
        assertEquals("6.8.0-155-generic", traces[0].resultText)
        assertEquals("done", traces[0].status)
    }

    @Test
    fun attachmentExtractorParsesPlainPdfTextStream() {
        val fakePdf = """%PDF-1.4
1 0 obj << /Length 48 >>
stream
BT /F1 12 Tf (Hello Local AI PDF) Tj ET
endstream
endobj
%%EOF""".toByteArray(Charsets.ISO_8859_1)
        val extracted = AttachmentExtractor.extractPdfText(fakePdf)
        assertTrue(extracted.contains("Hello Local AI PDF"))
    }
}

package it.cassetto.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatsTest {
    @Test fun encodings() {
        assertEquals("è già", decode("è già".toByteArray(), false))
        assertEquals("è già", decode("è già".toByteArray(charset("windows-1252")), false))
        assertEquals("è già", decode("\uFEFFè già".toByteArray(), false))
        assertEquals("è già", decode(byteArrayOf(-1, -2) + "è già".toByteArray(Charsets.UTF_16LE), false))
        assertEquals("", decode(ByteArray(0), false))
        assertEquals("", decode(ByteArray(0), true))
    }

    /** Un file troppo grande arriva tagliato in un punto qualsiasi. */
    @Test fun cutAnywhere() {
        assertEquals("prima", decode("prima\nsecon".toByteArray(), true))
        val whole = "aè€😀b"
        val bytes = whole.toByteArray()
        for (n in 1..bytes.size) {
            val text = decode(bytes.copyOf(n), true)
            assertTrue("$n: $text", whole.startsWith(text) && text.toByteArray().size > n - 4)
        }
        assertEquals("aè", decode("aè".toByteArray(charset("windows-1252")) + 'x'.code.toByte(), true).dropLast(1))
    }

    @Test fun binaryOrText() {
        assertTrue(looksLikeText("ciao\n\tè".toByteArray()))
        assertTrue(looksLikeText("ciao".toByteArray(Charsets.UTF_16)))
        assertFalse(looksLikeText(byteArrayOf(0x50, 0x4B, 3, 4)))
    }

    @Test fun csv() {
        assertEquals(listOf(listOf("a", "b"), listOf("1,5", "x \"y\"\nz")), parseCsv("a;b\r\n1,5;\"x \"\"y\"\"\nz\"\r\n"))
        assertEquals(listOf(listOf("a", ""), listOf("", "b")), parseCsv("a,\n,b"))
        assertEquals(listOf(listOf("a,b", "c")), parseCsv("a,b\tc", '\t'))
        // I fogli convertiti dal server usano sempre la virgola, anche se il titolo contiene altro.
        assertEquals(listOf(listOf("uno; due; tre"), listOf("1", "2")), parseCsv("uno; due; tre\n1,2\n", ','))
        assertEquals(emptyList<List<String>>(), parseCsv(""))
    }

    @Test fun longLines() = assertEquals(listOf("a", "b".repeat(2000), "b"), lines("a\n" + "b".repeat(2001)))

    @Test fun macIcon() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
        val icon = "icns".toByteArray() + byteArrayOf(0, 0, 0, 24) + "ic07".toByteArray() + byteArrayOf(0, 0, 0, 16) + png
        assertArrayEquals(png, pngInIcns(icon))
        assertNull(pngInIcns("altro".toByteArray()))
    }

    @Test fun kinds() {
        assertEquals(Kind.Document, kindOf("Relazione.DOCX"))
        assertEquals(Kind.Unknown, kindOf("Makefile"))
        assertEquals("json", previewType("a.xlsx"))
        assertEquals("jpg", previewType("a.psd"))
        assertNull(previewType("a.pdf"))
    }

    /** Su HTTP semplice la password può andare solo verso una rete privata. */
    @Test fun privateHosts() {
        for (h in listOf("localhost", "server", "server.local", "nas.tail1234.ts.net", "10.0.2.2", "127.0.0.1", "192.168.1.5", "172.16.0.1", "172.31.255.1", "100.64.0.1", "100.127.0.1", "[::1]", "[fd7a:115c:a1e0::1]"))
            assertTrue(h, isPrivate(h))
        for (h in listOf("", "example.com", "8.8.8.8", "134744072", "0x08080808", "100.63.0.1", "100.128.0.1", "172.32.0.1", "192.169.0.1", "10.0.0.1.example.com", "10.example.com", "1.2.3", "256.1.1.1", "[2001:db8::1]", "ts.net", "local.evil.com"))
            assertFalse(h, isPrivate(h))
    }
}

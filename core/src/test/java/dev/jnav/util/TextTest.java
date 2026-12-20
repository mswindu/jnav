package dev.jnav.util;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TextTest {
    private static final String ERROR = "C:\\work\\Приложение.java:10: error: cannot find symbol\n  symbol:   method x()\n";

    private static byte[] concat(byte[] a, byte[] b) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(a);
        out.writeBytes(b);
        return out.toByteArray();
    }

    @Test
    void utf8IsReadWithOrWithoutItsBom() {
        assertEquals(ERROR, Text.decode(ERROR.getBytes(StandardCharsets.UTF_8)));
        // Out-File -Encoding utf8 in Windows PowerShell 5.1
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        assertEquals(ERROR, Text.decode(concat(bom, ERROR.getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void utf16WithABomIsRead() {
        // '>' and Out-File in Windows PowerShell 5.1 write UTF-16LE with a BOM
        assertEquals(ERROR, Text.decode(concat(new byte[] {(byte) 0xFF, (byte) 0xFE}, ERROR.getBytes(StandardCharsets.UTF_16LE))));
        assertEquals(ERROR, Text.decode(concat(new byte[] {(byte) 0xFE, (byte) 0xFF}, ERROR.getBytes(StandardCharsets.UTF_16BE))));
    }

    @Test
    void utf16WithoutABomIsRead() {
        // ASCII in UTF-16 is valid UTF-8 too: it would be read with a NUL after every character
        String ascii = "App.java:10: error: cannot find symbol\n";
        assertEquals(ascii, Text.decode(ascii.getBytes(StandardCharsets.UTF_16LE)));
        assertEquals(ascii, Text.decode(ascii.getBytes(StandardCharsets.UTF_16BE)));
        // a character with a NUL low byte (U+0400) does not hide it
        String mixed = "App.java:10: error: cannot find symbol \u0400\n";
        assertEquals(mixed, Text.decode(mixed.getBytes(StandardCharsets.UTF_16LE)));
    }

    @Test
    void textInAnotherEncodingIsReadWithTheSystemEncoding() {
        // a localized javac writes in the system's encoding (e.g. windows-1251)
        String ru = "App.java:10: ошибка: не удается найти символ\n";
        byte[] cp1251 = ru.getBytes(Charset.forName("windows-1251"));
        assertEquals(ru, Text.decode(cp1251, Charset.forName("windows-1251")));
        // a system encoding that cannot read it (C locale on Linux) loses the letters, not the call
        String ascii = Text.decode(cp1251, StandardCharsets.US_ASCII);
        assertTrue(ascii.startsWith("App.java:10: "), ascii);
        String any = Text.decode(cp1251);
        assertTrue(any.startsWith("App.java:10: "), any);
    }

    @Test
    void nothingIsEmpty() {
        assertEquals("", Text.decode(new byte[0]));
    }

    @Test
    void credentialsAreHiddenAndOtherTextIsNot() {
        Map<String, String> texts = Map.of(
                "'http://bob:p'q@h/x'", "'http://***@h/x'",
                "http://bob:p@ss@h/x", "http://***@h/x",
                "http://bob:cut-off", "http://***",
                "local-repo (file://C:\\Users\\me@corp\\proj/lib)", "local-repo (file://C:\\Users\\me@corp\\proj/lib)",
                "file://C:\\repo", "file://C:\\repo",
                "http://nexus:${port}/repo", "http://nexus:${port}/repo",
                "ssh://github.com:org/repo.git", "ssh://github.com:org/repo.git");
        texts.forEach((text, hidden) -> assertEquals(hidden, Text.withoutCredentials(text)));
    }
}

package dev.jnav.mcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpServerTest {
    @TempDir
    Path dir;

    @Test
    void badMessagesGetErrorsAndDoNotStopTheServer() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        McpServer s = new McpServer(new PrintStream(bytes, true, StandardCharsets.UTF_8), dir);
        String in = String.join("\n",
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":null}",
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":{\"x\":1}}",
                "not json",
                "42",
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"initialize\",\"params\":{\"protocolVersion\":{}}}",
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ping\"}");
        s.loop(new BufferedReader(new StringReader(in)));
        String out = bytes.toString(StandardCharsets.UTF_8);
        String[] lines = out.strip().split("\n");
        assertEquals(6, lines.length, out);
        assertTrue(lines[0].contains("\"id\":1") && lines[0].contains("-32600"), lines[0]);
        assertTrue(lines[2].contains("-32700"), lines[2]);
        assertTrue(lines[4].contains("\"protocolVersion\":\"2025-11-25\""), lines[4]);
        assertTrue(lines[5].contains("\"id\":4") && lines[5].contains("result"), lines[5]);
    }
}

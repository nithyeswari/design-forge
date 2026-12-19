package com.example.traceagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.adk.agents.LlmAgent;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TraceAgentTest {
    @TempDir
    Path temp;

    @Test
    void withoutADatabaseNothingMentionsPayments() {
        String instruction = TraceAgent.instruction("A shop: web -> orders", false);

        assertTrue(instruction.contains("The system: A shop: web -> orders"));
        assertFalse(instruction.toLowerCase().contains("payment"), instruction);
        assertEquals(4, toolCount(null));
    }

    @Test
    void withADatabaseThePaymentToolsAreAdded() {
        assertTrue(TraceAgent.instruction(null, true).contains("getPaymentByTraceId"));
        assertFalse(TraceAgent.instruction(null, true).contains("The system:"));
        assertEquals(6, toolCount(new PaymentTools("jdbc:none", "u", "p")));
    }

    private int toolCount(PaymentTools payments) {
        var agent = (LlmAgent) TraceAgent.create(new TraceTools(null, 1), payments, new CodeTools(temp), null, "model");
        return agent.tools().blockingGet().size();
    }

    @Test
    void downloadsTheWholeRepoOrOnePath() throws IOException {
        byte[] archive = archive("repo-abc/app/Main.kt", "repo-abc/docs/a.yaml", "repo-abc/../../evil.java");

        assertEquals(1, SourceDownload.extract(archive, Files.createDirectory(temp.resolve("one")), "app/"));
        Path all = Files.createDirectories(temp.resolve("x/all"));
        assertEquals(2, SourceDownload.extract(archive, all, ""));
        assertTrue(Files.exists(all.resolve("docs/a.yaml")));
        assertFalse(Files.exists(temp.resolve("evil.java")) || Files.exists(temp.resolve("x/evil.java")));
    }

    private static byte[] archive(String... paths) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(out)) {
            for (String path : paths) {
                byte[] block = new byte[1024];
                byte[] name = path.getBytes(StandardCharsets.UTF_8);
                System.arraycopy(name, 0, block, 0, name.length);
                System.arraycopy("00000000002".getBytes(StandardCharsets.UTF_8), 0, block, 124, 11);
                block[156] = '0';
                Arrays.fill(block, 512, 514, (byte) 'x');
                gzip.write(block);
            }
            gzip.write(new byte[1024]);
        }
        return out.toByteArray();
    }
}

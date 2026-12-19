package com.example.traceagent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CodeToolsTest {
    @TempDir
    Path temp;

    private CodeTools tools;

    @BeforeEach
    void setUp() throws IOException {
        Path root = Files.createDirectory(temp.resolve("src"));
        Files.writeString(root.resolve("Pay.java"), "class Pay {\n  // Gateway returned 500\n}\n");
        Files.writeString(root.resolve(".env"), "SECRET=Gateway returned 500\n");
        Files.writeString(temp.resolve("Outside.java"), "class Outside {}\n");
        tools = new CodeTools(root);
    }

    @Test
    void findsTextWithPathAndLine() {
        Map<String, Object> result = tools.searchCode("gateway RETURNED");

        assertEquals(1, result.get("count"));
        assertEquals(List.of("Pay.java:2: // Gateway returned 500"), result.get("matches"));
    }

    @Test
    void readsFileInsideRoot() {
        assertTrue(String.valueOf(tools.readSourceFile("Pay.java").get("content")).contains("class Pay"));
    }

    @Test
    void refusesPathsOutsideRoot() {
        for (String bad : List.of("../Outside.java", temp.resolve("Outside.java").toString(), "..", "")) {
            assertTrue(tools.readSourceFile(bad).containsKey("error"), bad);
        }
    }

    @Test
    void refusesFileTypesOutsideTheAllowList() {
        assertTrue(tools.readSourceFile(".env").containsKey("error"));
    }

    @Test
    void rejectsShortQueries() {
        assertTrue(tools.searchCode("ab").containsKey("error"));
        assertTrue(tools.searchCode(null).containsKey("error"));
    }
}

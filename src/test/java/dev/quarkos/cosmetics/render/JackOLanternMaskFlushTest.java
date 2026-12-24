package dev.quarkos.cosmetics.render;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JackOLanternMaskFlushTest {
    private static final Path SOURCE_RELATIVE = Path.of(
            "src", "main", "java", "dev", "quarkos", "cosmetics", "render", "JackOLanternMask.java");

    @Test
    void deferredFlushDoesNotCallGlFinish() throws IOException {
        Path sourcePath = locateSourceFile();
        assertNotNull(sourcePath, "Could not locate " + SOURCE_RELATIVE + " from " + Path.of("").toAbsolutePath());

        String source = Files.readString(sourcePath);
        String flushBody = extractMethodBody(source, "public static void flush()");

        assertTrue(flushBody.contains("source.endBatch()"),
                "Expected JackOLanternMask.flush() to submit its batch via source.endBatch()");
        assertFalse(flushBody.contains("glFinish("),
                "JackOLanternMask.flush() must not call glFinish() on the render thread every frame");
    }

    private static Path locateSourceFile() {
        Path dir = Path.of("").toAbsolutePath();
        while (dir != null) {
            Path candidate = dir.resolve(SOURCE_RELATIVE);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
            dir = dir.getParent();
        }
        return null;
    }

    private static String extractMethodBody(String source, String signature) {
        int sigIndex = source.indexOf(signature);
        assertTrue(sigIndex >= 0, "Could not find method signature: " + signature);
        int openBrace = source.indexOf('{', sigIndex + signature.length());
        assertTrue(openBrace >= 0, "Could not find opening brace for: " + signature);

        int depth = 0;
        boolean inLineComment = false;
        boolean inBlockComment = false;
        boolean inString = false;
        boolean inChar = false;

        for (int i = openBrace; i < source.length(); i++) {
            char c = source.charAt(i);
            char next = i + 1 < source.length() ? source.charAt(i + 1) : '\0';

            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                }
                continue;
            }
            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false;
                    i++;
                }
                continue;
            }
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (inChar) {
                if (c == '\\') {
                    i++;
                } else if (c == '\'') {
                    inChar = false;
                }
                continue;
            }

            if (c == '/' && next == '/') {
                inLineComment = true;
                i++;
            } else if (c == '/' && next == '*') {
                inBlockComment = true;
                i++;
            } else if (c == '"') {
                inString = true;
            } else if (c == '\'') {
                inChar = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return source.substring(openBrace, i + 1);
                }
            }
        }
        throw new IllegalStateException("Unterminated method body for: " + signature);
    }
}

package io.github.brucekp.rowdiff;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CliSmokeTest {

    @Test
    void versionExitsZeroAndPrintsVersion() {
        String stdout = captureStdout(() -> CliMain.execute("--version"));
        assertEquals("rowdiff 0.1.0", stdout.trim());
    }

    @Test
    void helpExitsZero() {
        int[] exit = new int[1];
        captureStdout(() -> exit[0] = CliMain.execute("--help"));
        assertEquals(0, exit[0]);
    }

    @Test
    void missingRequiredOptionsExitTwo() {
        assertEquals(2, CliMain.execute());
    }

    private static String captureStdout(java.util.function.IntSupplier action) {
        PrintStream original = System.out;
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        System.setOut(new PrintStream(buffer, true, StandardCharsets.UTF_8));
        try {
            action.getAsInt();
        } finally {
            System.setOut(original);
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }
}
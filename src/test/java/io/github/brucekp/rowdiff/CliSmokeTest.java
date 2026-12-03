package io.github.brucekp.rowdiff;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class CliSmokeTest {

    @Test
    void versionExitsZero() {
        assertEquals(0, CliMain.execute("--version"));
    }
}
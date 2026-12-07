package dev.aikido.agent.wrappers.sidequest;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.SequenceInputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ServletFormTest {
    @Test
    void partialReadCanBeReplayedWithoutLosingTheUnreadBytes() throws Exception {
        byte[] bytes = "challenge=a%2Bb+z&extra=ignored".getBytes(StandardCharsets.UTF_8);
        var source = new ByteArrayInputStream(bytes) {
            @Override
            public int available() {
                // The servlet has received the prefix but the rest is not ready during the lookup.
                return pos == 0 ? 8 : 0;
            }
        };

        var form = new ServletForm();
        assertNull(form.read(source, bytes.length, System.nanoTime() + TimeUnit.SECONDS.toNanos(5)));
        assertTrue(form.started());
        assertFalse(form.complete());
        assertEquals(8, form.bufferedLength());
        assertArrayEquals(bytes, new SequenceInputStream(form.bufferedBody(), source).readAllBytes());
    }
}

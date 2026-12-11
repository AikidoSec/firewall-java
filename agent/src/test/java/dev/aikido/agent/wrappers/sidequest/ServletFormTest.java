package dev.aikido.agent.wrappers.sidequest;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ServletFormTest {
    @Test
    void stopsReadingAnOversizedUnknownLengthBodyAndPreservesItsPrefix() throws Exception {
        byte[] bytes = "challenge=large".getBytes(StandardCharsets.UTF_8);
        var source = new ByteArrayInputStream(bytes);
        var form = new ServletForm();
        int limit = 5;

        assertNull(form.read(
                source, -1, limit, System.nanoTime() + TimeUnit.SECONDS.toNanos(5), () -> source.available() == 0));
        assertFalse(form.complete());
        assertEquals(limit + 1, form.bufferedLength());
        assertArrayEquals(bytes, form.readRemaining(source));
    }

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
        assertNull(form.read(
                source, bytes.length, bytes.length, System.nanoTime() + TimeUnit.SECONDS.toNanos(5), () -> false));
        assertFalse(form.complete());
        assertEquals(8, form.bufferedLength());
        assertArrayEquals(bytes, form.readRemaining(source));
        assertArrayEquals(bytes, form.bufferedBody().readAllBytes());
    }
}

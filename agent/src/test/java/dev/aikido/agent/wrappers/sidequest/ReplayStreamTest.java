package dev.aikido.agent.wrappers.sidequest;

import static org.junit.jupiter.api.Assertions.*;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import org.junit.jupiter.api.Test;

class ReplayStreamTest {
    @Test
    void replaysPrefixAndThenReadsTheRemainingServletStream() throws IOException {
        var original = new TestInputStream(new byte[] {3, 4});
        var replay = new JakartaSidequestRequest.ReplayStream(
                new ByteArrayInputStream(new byte[] {1, 2}), 2, original, false);
        assertTrue(replay.isReady());
        assertFalse(replay.isFinished());
        assertEquals(1, replay.read());
        assertArrayEquals(new byte[] {2, 3, 4}, replay.readAllBytes());
        assertTrue(replay.isFinished());
    }

    @Test
    void notifiesTheApplicationOfBufferedBytesBeforeCompletion() throws IOException {
        var original = new TestInputStream(new byte[0]);
        var replay =
                new JakartaSidequestRequest.ReplayStream(new ByteArrayInputStream(new byte[] {1}), 1, original, true);
        var callbacks = new StringBuilder();
        replay.setReadListener(new ReadListener() {
            @Override
            public void onDataAvailable() throws IOException {
                assertTrue(replay.isReady());
                assertEquals(1, replay.read());
                callbacks.append("data ");
            }

            @Override
            public void onAllDataRead() {
                assertTrue(replay.isFinished());
                callbacks.append("complete");
            }

            @Override
            public void onError(Throwable throwable) {
                fail(throwable);
            }
        });
        original.listener.onAllDataRead();
        original.listener.onAllDataRead();
        assertEquals("data complete", callbacks.toString());
    }

    private static final class TestInputStream extends ServletInputStream {
        private final ByteArrayInputStream bytes;
        private ReadListener listener;

        private TestInputStream(byte[] bytes) {
            this.bytes = new ByteArrayInputStream(bytes);
        }

        @Override
        public int read() {
            return bytes.read();
        }

        @Override
        public boolean isFinished() {
            return bytes.available() == 0;
        }

        @Override
        public boolean isReady() {
            return !isFinished();
        }

        @Override
        public void setReadListener(ReadListener listener) {
            this.listener = listener;
        }
    }
}

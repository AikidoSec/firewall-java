package dev.aikido.agent.wrappers.sidequest;

import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.sidequest.Sidequest;
import dev.aikido.agent_api.storage.SidequestWatchlist;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.io.UnsupportedEncodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

// Keep replay and parameter handling in sync with JavaxSidequestRequest.
public final class JakartaSidequestRequest extends HttpServletRequestWrapper {
    private ServletInputStream original;
    private ServletForm form;
    private ReplayStream stream;
    private BufferedReader reader;
    private Map<String, String[]> parameters;
    private boolean bodyAccessed;

    public JakartaSidequestRequest(HttpServletRequest request) {
        super(request);
    }

    public Sidequest.Decoy tryDecoy(SidequestWatchlist.Settings settings, ContextObject context, String path) {
        return Sidequest.tryRequest(settings, context, path, getContentType(), this::readForm, this::formCharset);
    }

    public Sidequest.Decoy tryDecoy(
            SidequestWatchlist.Settings settings, ContextObject context, String path, Supplier<String> formEncoding) {
        Supplier<Charset> formCharset = () -> {
            String encoding = formEncoding.get();
            return encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
        };
        return Sidequest.tryRequest(
                settings, context, path, getMethod(), getContentType(), this::readForm, formCharset);
    }

    public static DecoyWriteResult writeDecoy(HttpServletResponse response, Sidequest.Decoy decoy) {
        if (response.isCommitted()) {
            return DecoyWriteResult.NOT_STARTED;
        }
        var originalHeaders = new LinkedHashMap<String, List<String>>();
        for (String name : response.getHeaderNames()) {
            if (Sidequest.keepOriginalResponseHeader(name)) {
                originalHeaders.put(name, List.copyOf(response.getHeaders(name)));
            }
        }
        try {
            // Servlet responses cannot reliably remove individual headers without resetting.
            response.reset();
            originalHeaders.forEach((name, values) -> values.forEach(value -> response.addHeader(name, value)));
            response.setStatus(decoy.status());
            decoy.headers().forEach(response::setHeader);
            if (decoy.body().length > 0) {
                response.setContentLength(decoy.body().length);
                response.getOutputStream().write(decoy.body());
            }
            response.flushBuffer();
            return DecoyWriteResult.WRITTEN;
        } catch (IOException | RuntimeException failure) {
            LogManager.getLogger(JakartaSidequestRequest.class).debug("Could not write Sidequest decoy: %s", failure);
            try {
                if (!response.isCommitted()) {
                    response.reset();
                    originalHeaders.forEach((name, values) -> values.forEach(value -> response.addHeader(name, value)));
                    response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
                    response.setContentLength(0);
                    response.flushBuffer();
                }
            } catch (IOException | RuntimeException fallbackFailure) {
                LogManager.getLogger(JakartaSidequestRequest.class)
                        .debug("Could not finish Sidequest error response: %s", fallbackFailure);
            }
            return DecoyWriteResult.FAILED_AFTER_TAKEOVER;
        }
    }

    public byte[] readForm(int limit, long deadline) throws IOException {
        long length = getContentLengthLong();
        if (!Sidequest.canReadForm(getContentType(), getHeader("Content-Encoding"), length, limit)
                || ServletForm.leaveUnknownLengthPostToContainer(length, getMethod(), getContentType())) {
            return null;
        }
        form = new ServletForm();
        original = super.getInputStream();
        return form.read(original, length, limit, deadline, original::isFinished);
    }

    public boolean acquiredInputStream() {
        return original != null;
    }

    private Charset formCharset() {
        return ServletForm.charset(getCharacterEncoding());
    }

    @Override
    public ServletInputStream getInputStream() {
        if (reader != null) {
            throw new IllegalStateException("getReader() has already been called");
        }
        bodyAccessed = true;
        return stream();
    }

    @Override
    public BufferedReader getReader() throws IOException {
        if (reader == null) {
            if (bodyAccessed) {
                throw new IllegalStateException("getInputStream() has already been called");
            }
            Charset charset;
            try {
                charset = formCharset();
            } catch (IllegalArgumentException e) {
                throw new UnsupportedEncodingException(e.getMessage());
            }
            reader = new BufferedReader(new InputStreamReader(stream(), charset));
            bodyAccessed = true;
        }
        return reader;
    }

    private ReplayStream stream() {
        if (stream == null) {
            stream = new ReplayStream(form.bufferedBody(), form.bufferedLength(), original, form.complete());
        }
        return stream;
    }

    @Override
    public Map<String, String[]> getParameterMap() {
        if (parameters == null) {
            parameters = form.parameters(
                    super::getParameterMap,
                    getCharacterEncoding(),
                    !bodyAccessed && "POST".equals(getMethod()) && Sidequest.isUrlEncodedForm(getContentType()),
                    this::readParameterBody);
        }
        return parameters;
    }

    private byte[] readParameterBody() {
        try {
            return form.readRemaining(original);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Override
    public String getParameter(String name) {
        String[] values = getParameterValues(name);
        return values == null ? null : values[0];
    }

    @Override
    public String[] getParameterValues(String name) {
        return getParameterMap().get(name);
    }

    @Override
    public Enumeration<String> getParameterNames() {
        return Collections.enumeration(getParameterMap().keySet());
    }

    public static final class ReplayStream extends ServletInputStream {
        private final InputStream prefix;
        private final ServletInputStream original;
        private final boolean complete;
        private int remaining;

        public ReplayStream(InputStream prefix, int remaining, ServletInputStream original, boolean complete) {
            this.prefix = prefix;
            this.original = original;
            this.complete = complete;
            this.remaining = remaining;
        }

        @Override
        public int read() throws IOException {
            if (remaining > 0) {
                remaining--;
                return prefix.read();
            }
            return complete ? -1 : original.read();
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) {
                return 0;
            }
            if (remaining > 0) {
                int read = prefix.read(bytes, offset, length);
                remaining -= read;
                return read;
            }
            return complete ? -1 : original.read(bytes, offset, length);
        }

        @Override
        public boolean isFinished() {
            return remaining == 0 && (complete || original.isFinished());
        }

        @Override
        public boolean isReady() {
            return remaining > 0 || (!complete && original.isReady());
        }

        @Override
        public void setReadListener(ReadListener listener) {
            original.setReadListener(new ReplayReadListener(this, listener));
        }

        @Override
        public void close() throws IOException {
            original.close();
        }
    }

    public static final class ReplayReadListener implements ReadListener {
        private final ReplayStream stream;
        private final ReadListener listener;
        private boolean completionReported;

        public ReplayReadListener(ReplayStream stream, ReadListener listener) {
            this.stream = stream;
            this.listener = listener;
        }

        @Override
        public void onDataAvailable() throws IOException {
            listener.onDataAvailable();
        }

        @Override
        public void onAllDataRead() throws IOException {
            if (!stream.isFinished()) {
                // A compliant listener drains the prefix while the replay stream is ready. If it returns early,
                // withhold completion rather than report a truncated body; the request may reach its async timeout.
                listener.onDataAvailable();
            }
            if (stream.isFinished() && !completionReported) {
                completionReported = true;
                listener.onAllDataRead();
            }
        }

        @Override
        public void onError(Throwable error) {
            listener.onError(error);
        }
    }
}

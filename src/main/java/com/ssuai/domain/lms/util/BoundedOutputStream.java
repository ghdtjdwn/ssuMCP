package com.ssuai.domain.lms.util;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.function.Supplier;

/**
 * Caps the number of bytes that may be written through it. As soon as a write would push the
 * running total past {@code maxBytes}, it throws the caller-supplied limit exception instead of
 * forwarding the bytes — turning the streaming download into a hard, mid-flight byte cap rather
 * than an after-the-fact size check.
 */
public class BoundedOutputStream extends FilterOutputStream {
    private final long maxBytes;
    private final Supplier<? extends RuntimeException> limitExceeded;
    private long written;

    public BoundedOutputStream(
            OutputStream out, long maxBytes, Supplier<? extends RuntimeException> limitExceeded) {
        super(out);
        this.maxBytes = maxBytes;
        this.limitExceeded = limitExceeded;
    }

    @Override
    public void write(int b) throws IOException {
        ensureCapacity(1);
        out.write(b);
        written++;
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
        ensureCapacity(len);
        out.write(b, off, len);
        written += len;
    }

    private void ensureCapacity(long incoming) {
        if (written + incoming > maxBytes) {
            throw limitExceeded.get();
        }
    }
}

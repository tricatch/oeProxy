package tricatch.oe.proxy.http.io;

import tricatch.oe.proxy.exception.MaxBufferExceedException;
import tricatch.oe.proxy.http.HTTP;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;

/**
 * Buffered line/byte reader over a socket InputStream.
 *
 * Deliberately does NOT extend java.io.BufferedInputStream: its read() methods are
 * synchronized, and a virtual thread blocked inside a synchronized method while
 * waiting for socket data pins its carrier thread instead of yielding it. With many
 * idle keep-alive connections blocked on a read (waiting up to the configured
 * read-timeout for the next byte), pinning can starve the whole virtual-thread pool.
 * Each instance here is only ever driven by a single thread at a time, so no
 * synchronization is needed to begin with.
 */
public class HttpStreamReader implements Closeable {

    private final InputStream in;
    private final byte[] buf;
    private int pos = 0;
    private int count = 0;
    private volatile long lastReadNanos = System.nanoTime();
    private volatile OnTimeout onTimeout = null;

    /** Decides what a read that timed out does; it may set another timeout first. */
    @FunctionalInterface
    public interface OnTimeout {
        /** @return whether to go on reading; false lets the SocketTimeoutException through */
        boolean readAgain() throws IOException;
    }

    /**
     * Creates HttpStreamReader with specified buffer size
     * @param in input stream
     * @param size buffer size
     */
    public HttpStreamReader(InputStream in, int size) {
        this.in = in;
        this.buf = new byte[size];
    }

    private int fill() throws IOException {
        // Empty before the read: after one that times out, the bytes consumed long ago would
        // otherwise be taken for new ones.
        pos = 0;
        count = 0;
        count = readIn(buf, 0, buf.length);
        return count;
    }

    private int readIn(byte[] b, int off, int len) throws IOException {
        while (true) {
            try {
                int n = in.read(b, off, len);
                lastReadNanos = System.nanoTime();
                return n;
            } catch (SocketTimeoutException e) {
                OnTimeout handler = onTimeout;
                if (handler == null || !handler.readAgain()) throw e;
            }
        }
    }

    /** Sets who is asked when a read times out, in the middle of a message as well; null for nobody. */
    public void setOnTimeout(OnTimeout onTimeout) {
        this.onTimeout = onTimeout;
    }

    /** {@link System#nanoTime()} of the last time data (or the end of the stream) arrived. */
    public long getLastReadNanos() {
        return lastReadNanos;
    }

    /**
     * Blocks until a byte is buffered or the stream ends, consuming nothing, so a caller can
     * safely repeat it after a SocketTimeoutException.
     *
     * @return false when the stream ended
     */
    public boolean awaitData() throws IOException {
        return pos < count || fill() != -1;
    }

    public int read() throws IOException {
        if (pos >= count) {
            if (fill() == -1) return -1;
        }
        return buf[pos++] & 0xFF;
    }

    public int read(byte[] b) throws IOException {
        return read(b, 0, b.length);
    }

    public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) return 0;

        if (pos >= count) {
            // Bypass the internal buffer for large reads once it's drained, same as BufferedInputStream.
            if (len >= buf.length) return readIn(b, off, len);
            if (fill() == -1) return -1;
        }

        int avail = count - pos;
        int n = Math.min(avail, len);
        System.arraycopy(buf, pos, b, off, n);
        pos += n;
        return n;
    }

    public void close() throws IOException {
        in.close();
    }

    /**
     * Reads a line up to the maximum length and stores it in the provided byte array
     * Recognizes CRLF(\r\n) or LF(\n) as line terminators
     * Expands buffer by 2x when line terminator is not found, but does not exceed max
     *
     * @param buffer byte array to store the line
     * @param max maximum number of bytes to read
     * @return actual number of bytes read, or -1 if end of stream is reached
     * @throws IOException when I/O error occurs
     */
    public int readLine(ByteBuffer buffer, int max) throws IOException {
        if (buffer == null) {
            throw new NullPointerException("Buffer cannot be null");
        }
        if (max < 0) {
            throw new IllegalArgumentException("Max length cannot be negative");
        }
        if (buffer.getBuffer().length > max) {
            throw new IllegalArgumentException("Buffer length cannot exceed max (" + buffer.getBuffer().length + ", " + max + ")" );
        }

        int bytesRead = 0;
        int ch;
        boolean foundCR = false;

        while (bytesRead < max) {
            ch = read();

            if (ch == -1) {
                // End of stream reached
                if (bytesRead > 0) {
                    buffer.setLength(bytesRead);
                    return bytesRead;
                }
                return -1;
            }

            if (ch == '\r') {
                foundCR = true;
                continue;
            }

            if (ch == '\n') {
                // Found CRLF or LF, so end of line
                buffer.setLength(bytesRead);
                return bytesRead;
            }

            if (foundCR) {
                // CR followed by non-LF character, add CR to buffer.
                // bytesRead can already be at max here (this iteration writes CR *and* ch),
                // so re-check against max — not just the buffer's current capacity — before
                // writing, otherwise a capped-at-max buffer overflows by one byte.
                if (bytesRead >= max) {
                    buffer.setLength(bytesRead);
                    throw new IOException("Maximum line length (" + max + ") exceeded without finding line terminator");
                }
                if (bytesRead >= buffer.getBuffer().length) {
                    // Buffer is full, expand it
                    expandBuffer(buffer, max);
                }
                buffer.getBuffer()[bytesRead++] = (byte) '\r';
                foundCR = false;
            }

            if (bytesRead >= max) {
                buffer.setLength(bytesRead);
                throw new IOException("Maximum line length (" + max + ") exceeded without finding line terminator");
            }
            if (bytesRead >= buffer.getBuffer().length) {
                // Buffer is full, expand it
                expandBuffer(buffer, max);
            }
            buffer.getBuffer()[bytesRead++] = (byte) ch;
        }

        // Reached maximum length without finding line terminator
        buffer.setLength(bytesRead);
        throw new IOException("Maximum line length (" + max + ") exceeded without finding line terminator");
    }

    /**
     * Reads all HTTP headers and populates the provided HeaderLines object
     * Stops reading when an empty line (CRLF only) is encountered
     *
     * @param headers HeaderLines object to populate with headers
     * @param maxLineLength maximum length for each header line
     * @return total number of bytes read, or -1 if the stream ended before the empty line did
     * @throws IOException when I/O error occurs
     */
    public int readHeaders(HeaderLines headers, int maxLineLength) throws IOException {
        return readHeaders(headers, maxLineLength, 0);
    }

    /** As above, ignoring up to {@code leadingEmptyLines} empty lines before the first header. */
    public int readHeaders(HeaderLines headers, int maxLineLength, int leadingEmptyLines) throws IOException {
        if (headers == null) {
            throw new NullPointerException("Headers cannot be null");
        }
        if (maxLineLength <= 0) {
            throw new IllegalArgumentException("Max line length must be positive");
        }

        headers.clear(); // Clear existing headers
        int totalBytesRead = 0;


        while (true) {
            ByteBuffer lineBuffer = new ByteBuffer(HTTP.INIT_HEADER_LENGTH);
            int bytesRead = readLine(lineBuffer, maxLineLength);

            if (bytesRead == -1) {
                // Without the empty line the block is cut short: a header that is missing (a
                // Content-Length, say) would change what the message means.
                headers.clear();
                return -1;
            }

            totalBytesRead += bytesRead;
            totalBytesRead += 2; // Add CRLF bytes

            // Check if this is an empty line (end of headers)
            if (bytesRead == 0) {
                if (headers.size() == 0 && leadingEmptyLines-- > 0) continue;
                break;
            }

            if (totalBytesRead > HTTP.MAX_HEADER_BLOCK_LENGTH || headers.size() >= HTTP.MAX_HEADER_LINES) {
                throw new MaxBufferExceedException("header block too large - max=" + HTTP.MAX_HEADER_BLOCK_LENGTH
                        + " bytes, " + HTTP.MAX_HEADER_LINES + " lines");
            }

            // Add header line directly to the list
            headers.add(lineBuffer);
        }

        return totalBytesRead;
    }


    /**
     * Expands buffer by 2x but does not exceed max
     *
     * @param oldBuffer existing buffer
     * @param max maximum allowed size
     * @return expanded buffer
     */
    private void expandBuffer(ByteBuffer oldBuffer, int max) throws MaxBufferExceedException {
        int newSize = Math.min(oldBuffer.getBuffer().length * 2, max);
        if (newSize <= oldBuffer.getBuffer().length) {
            // Cannot expand further
            throw new MaxBufferExceedException("expand buffer error - max=" + max);
        }

        byte[] newBuffer = new byte[newSize];

        System.arraycopy(oldBuffer.getBuffer(), 0, newBuffer, 0, oldBuffer.getBuffer().length);

        oldBuffer.setBuffer(newBuffer);
    }


}

package tricatch.oe.proxy.http.io;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpStreamReaderTest {

    /** Gives one part per read; a null part is a read that times out. */
    private static InputStream parts(String... parts) {
        Deque<String> left = new ArrayDeque<>();
        for (String p : parts) left.add(p == null ? "" : p);
        return new InputStream() {
            @Override
            public int read() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                String part = left.poll();
                if (part == null) return -1;
                if (part.isEmpty()) throw new SocketTimeoutException("Read timed out");
                byte[] bytes = part.getBytes(StandardCharsets.US_ASCII);
                System.arraycopy(bytes, 0, b, off, bytes.length);
                return bytes.length;
            }
        };
    }

    @Test
    void afterATimeout_whatWasReadBeforeDoesNotComeAgain() throws Exception {
        HttpStreamReader reader = new HttpStreamReader(parts("first", null, "second"), 64);
        byte[] b = new byte[5];
        assertThat(reader.read(b)).isEqualTo(5);

        assertThatThrownBy(reader::awaitData).isInstanceOf(SocketTimeoutException.class);
        assertThat(reader.awaitData()).isTrue();
        byte[] rest = new byte[16];
        int n = reader.read(rest);
        assertThat(new String(Arrays.copyOf(rest, n), StandardCharsets.US_ASCII)).isEqualTo("second");
    }

    @Test
    void aReadThatTimesOut_goesOnWhenTheHandlerSaysSo() throws Exception {
        HttpStreamReader reader = new HttpStreamReader(parts(null, "ab", null), 64);
        int[] asked = {0};
        reader.setOnTimeout(() -> ++asked[0] < 2);

        assertThat(reader.read()).isEqualTo('a');
        assertThat(reader.read()).isEqualTo('b');
        assertThatThrownBy(reader::read).isInstanceOf(SocketTimeoutException.class);
        assertThat(asked[0]).isEqualTo(2);
    }
}

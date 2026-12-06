package tricatch.oe.proxy.pass;

import org.junit.jupiter.api.Test;
import tricatch.oe.proxy.rewrite.RewriteRule;
import tricatch.oe.proxy.rewrite.RewriteRules;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

// The body text handling of Rewriting, without a connection.
class RewritingTest {

    private static final List<RewriteRule.Replace> A_TO_B = List.of(new RewriteRule.Replace("a", "b", false));

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] gzip(byte[] b) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream z = new GZIPOutputStream(out)) {
            z.write(b);
        }
        return out.toByteArray();
    }

    private static byte[] deflate(byte[] b, boolean raw) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (DeflaterOutputStream z = new DeflaterOutputStream(out, new Deflater(Deflater.DEFAULT_COMPRESSION, raw))) {
            z.write(b);
        }
        return out.toByteArray();
    }

    private static String note(ThrowingEdit edit) {
        try {
            edit.run();
        } catch (Rewriting.NoteException e) {
            return e.getMessage();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        throw new AssertionError("no note");
    }

    @FunctionalInterface
    private interface ThrowingEdit {
        void run() throws Exception;
    }

    @Test
    void everyEncodingItCanUndo_isUndone() throws Exception {
        assertThat(Rewriting.edit(utf8("aa"), null, null, A_TO_B)).isEqualTo(utf8("bb"));
        assertThat(Rewriting.edit(utf8("aa"), "identity", null, A_TO_B)).isEqualTo(utf8("bb"));
        assertThat(Rewriting.edit(gzip(utf8("aa")), "gzip", null, A_TO_B)).isEqualTo(utf8("bb"));
        assertThat(Rewriting.edit(gzip(utf8("aa")), " X-GZIP ", null, A_TO_B)).isEqualTo(utf8("bb"));
        // "deflate" is zlib-wrapped by the standard, raw from some servers: both are read.
        assertThat(Rewriting.edit(deflate(utf8("aa"), false), "deflate", null, A_TO_B)).isEqualTo(utf8("bb"));
        assertThat(Rewriting.edit(deflate(utf8("aa"), true), "deflate", null, A_TO_B)).isEqualTo(utf8("bb"));
    }

    @Test
    void aBodyItCannotEdit_isANote() throws Exception {
        assertThat(note(() -> Rewriting.edit(utf8("a"), "br", null, A_TO_B))).isEqualTo(RewriteRules.N_BODY_ENCODING);
        assertThat(note(() -> Rewriting.edit(utf8("a"), "gzip, br", null, A_TO_B))).isEqualTo(RewriteRules.N_BODY_ENCODING);
        assertThat(note(() -> Rewriting.edit(utf8("not gzip"), "gzip", null, A_TO_B))).isEqualTo(RewriteRules.N_BODY_BINARY);
        assertThat(note(() -> Rewriting.edit(new byte[]{(byte) 0xc3, 0x28}, null, null, A_TO_B))).isEqualTo(RewriteRules.N_BODY_BINARY);
        assertThat(note(() -> Rewriting.edit(utf8("a\0b"), null, null, A_TO_B))).isEqualTo(RewriteRules.N_BODY_BINARY);
        assertThat(note(() -> Rewriting.edit(utf8("a"), null, "text/plain; charset=no-such-charset", A_TO_B))).isEqualTo(RewriteRules.N_BODY_BINARY);
    }

    @Test
    void aCompressedBodyThatGrowsPastTheLimit_isANote() throws Exception {
        byte[] big = gzip(new byte[(int) RewriteRules.MAX_BODY + 1]);
        assertThat(big.length).isLessThan(1024 * 1024);
        assertThat(note(() -> Rewriting.edit(big, "gzip", null, A_TO_B))).isEqualTo(RewriteRules.N_BODY_SIZE);
    }

    @Test
    void aReplacementThatCannotBeMade_isANote() {
        // A group the pattern does not have.
        List<RewriteRule.Replace> group = List.of(new RewriteRule.Replace("(a)", "$2", true));
        assertThat(note(() -> Rewriting.edit(utf8("a"), null, null, group))).isEqualTo(RewriteRules.N_REPLACE_FAILED);
        // A character the charset does not have.
        List<RewriteRule.Replace> korean = List.of(new RewriteRule.Replace("a", "한", false));
        assertThat(note(() -> Rewriting.edit(utf8("a"), null, "text/plain; charset=ISO-8859-1", korean))).isEqualTo(RewriteRules.N_REPLACE_FAILED);
    }

    @Test
    void literalReplacements_takeDollarsAndBackslashesAsText() throws Exception {
        List<RewriteRule.Replace> literal = List.of(new RewriteRule.Replace("a.b", "$1\\x", false));
        assertThat(Rewriting.edit(utf8("a.b axb"), null, null, literal)).isEqualTo(utf8("$1\\x axb"));
        List<RewriteRule.Replace> regex = List.of(new RewriteRule.Replace("(?i)ID=(\\d+)", "id=$1-x", true));
        assertThat(Rewriting.edit(utf8("Id=4 ID=5"), null, null, regex)).isEqualTo(utf8("id=4-x id=5-x"));
        // A named group, which ${name} refers to; a digit right after it stays text.
        List<RewriteRule.Replace> named = List.of(new RewriteRule.Replace("id=(?<n>\\d+)", "id=${n}0", true));
        assertThat(Rewriting.edit(utf8("id=4"), null, null, named)).isEqualTo(utf8("id=40"));
    }

    @Test
    void theCharset_comesFromTheContentType() {
        assertThat(Rewriting.charset(null)).isEqualTo(StandardCharsets.UTF_8);
        assertThat(Rewriting.charset("application/json")).isEqualTo(StandardCharsets.UTF_8);
        assertThat(Rewriting.charset("text/html; CHARSET=\"iso-8859-1\"")).isEqualTo(StandardCharsets.ISO_8859_1);
        assertThat(Rewriting.charset("text/html;charset=EUC-KR").name()).isEqualTo("EUC-KR");
        assertThat(Rewriting.charset("text/html; charset=bogus!")).isNull();
    }

    @Test
    void aChunkedBody_isUnframed_withExtensionsAndTrailers() throws Exception {
        byte[] raw = utf8("3;ext=1\r\nabc\r\n2\r\nde\r\n0\r\nX-Trailer: 1\r\n\r\n");
        assertThat(Rewriting.dechunk(raw)).isEqualTo(utf8("abcde"));
        assertThat(Rewriting.dechunk(utf8("A\r\n0123456789\r\n0\r\n\r\n"))).isEqualTo(utf8("0123456789"));
    }

    @Test
    void aChunkedBodyThatEndsEarly_isANote() {
        assertThat(note(() -> Rewriting.dechunk(utf8("5\r\nab")))).isEqualTo(RewriteRules.N_BODY_READ);
        assertThat(note(() -> Rewriting.dechunk(utf8("3\r\nabc\r\n")))).isEqualTo(RewriteRules.N_BODY_READ);
        assertThat(note(() -> Rewriting.dechunk(utf8("zz\r\nabc\r\n0\r\n\r\n")))).isEqualTo(RewriteRules.N_BODY_READ);
    }
}

package tricatch.oe.proxy.standalone;

import io.github.tricatch.gotpache.cert.KeyTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CaGeneratorTest {

    @Test
    void generate_writesReadableCertAndKey(@TempDir Path dir) throws Exception {
        CaGenerator.Result result = new CaGenerator().generate(dir, "Test CA", false);

        assertThat(result.certPath()).exists();
        assertThat(result.keyPath()).exists();
        assertThat(result.certPath()).isEqualTo(dir.resolve("ca.cer").toAbsolutePath());
        assertThat(result.keyPath()).isEqualTo(dir.resolve("ca.pfx").toAbsolutePath());

        KeyTool keyTool = new KeyTool();
        var cert = keyTool.readCertificate(dir.toString(), "ca.cer");
        var key = keyTool.readPrivateKey(dir.toString(), "ca.pfx");

        assertThat(cert.getSubjectX500Principal().getName()).contains("Test CA");
        assertThat(key).isNotNull();
    }

    @Test
    void generate_usesDefaultName_whenNoneGiven(@TempDir Path dir) throws Exception {
        new CaGenerator().generate(dir, null, false);

        var cert = new KeyTool().readCertificate(dir.toString(), "ca.cer");
        assertThat(cert.getSubjectX500Principal().getName()).contains(CaGenerator.DEFAULT_NAME);
    }

    @Test
    void secondRun_withoutForce_fails(@TempDir Path dir) throws Exception {
        new CaGenerator().generate(dir, "Test CA", false);

        assertThatThrownBy(() -> new CaGenerator().generate(dir, "Test CA", false))
                .isInstanceOf(CaGenerator.AlreadyExistsException.class)
                .hasMessageContaining("already exists");
    }

    @Test
    void secondRun_withForce_succeeds(@TempDir Path dir) throws Exception {
        new CaGenerator().generate(dir, "First CA", false);
        CaGenerator.Result second = new CaGenerator().generate(dir, "Second CA", true);

        var cert = new KeyTool().readCertificate(dir.toString(), "ca.cer");
        assertThat(cert.getSubjectX500Principal().getName()).contains("Second CA");
        assertThat(second.certPath()).exists();
    }

    @Test
    void generate_createsOutDir_whenMissing(@TempDir Path parent) throws Exception {
        Path outDir = parent.resolve("nested").resolve("ca-dir");
        assertThat(Files.exists(outDir)).isFalse();

        CaGenerator.Result result = new CaGenerator().generate(outDir, "Nested CA", false);

        assertThat(Files.exists(outDir)).isTrue();
        assertThat(result.certPath()).exists();
    }

    @Test
    void theKey_isReadableByItsOwnerOnly(@TempDir Path dir) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.getFileStore(dir).supportsFileAttributeView("posix"));
        new CaGenerator().generate(dir, "Test CA", false);
        new CaGenerator().generate(dir, "Test CA", true);
        assertThat(java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("ca.pfx"))))
                .isEqualTo("rw-------");
    }

    @Test
    void aFailedReplacement_leavesTheOldPair(@TempDir Path dir) throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("os.name").startsWith("Windows")); // an open file is locked there
        new CaGenerator().generate(dir, "Old CA", false);
        byte[] cert = Files.readAllBytes(dir.resolve("ca.cer"));
        byte[] key = Files.readAllBytes(dir.resolve("ca.pfx"));
        for (String locked : new String[]{"ca.pfx", "ca.cer"}) {
            try (var open = new java.io.FileInputStream(dir.resolve(locked).toFile())) {
                assertThatThrownBy(() -> new CaGenerator().generate(dir, "New CA", true)).isInstanceOf(java.io.IOException.class);
            }
            assertThat(Files.readAllBytes(dir.resolve("ca.cer"))).as(locked).isEqualTo(cert);
            assertThat(Files.readAllBytes(dir.resolve("ca.pfx"))).as(locked).isEqualTo(key);
            try (var files = Files.list(dir)) {
                assertThat(files).as(locked).hasSize(2);
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"My Company, Inc", "Dev,O=Other", "a=b", "a+b", "a;b", "#a", " a ", "a\\b", "a\"b", "<a>", "한글"})
    void aName_isTakenAsItIs(String name, @TempDir Path dir) throws Exception {
        new CaGenerator().generate(dir, name, false);
        var subject = new javax.naming.ldap.LdapName(new KeyTool().readCertificate(dir.toString(), "ca.cer").getSubjectX500Principal().getName());
        assertThat(subject.size()).isEqualTo(1);
        assertThat(subject.getRdn(0).getValue()).isEqualTo(name);
    }

    @Test
    void theOldKey_isKept_whenItCannotBePutBack(@TempDir Path dir) throws Exception {
        new CaGenerator().generate(dir, "Old CA", false);
        byte[] key = Files.readAllBytes(dir.resolve("ca.pfx"));
        int[] moves = {0};
        CaGenerator failing = new CaGenerator() {
            @Override
            void move(Path from, Path to) throws java.io.IOException {
                if (++moves[0] >= 3) throw new java.io.IOException("in use"); // the new certificate, then the old key
                super.move(from, to);
            }
        };
        Path[] kept = new Path[1];
        assertThatThrownBy(() -> failing.generate(dir, "New CA", true)).isInstanceOf(java.io.IOException.class).satisfies(e -> {
            try (var files = Files.list(dir)) {
                kept[0] = files.filter(f -> f.getFileName().toString().endsWith(".old")).findFirst().orElseThrow();
            }
            assertThat(e.getMessage()).contains(kept[0].getFileName().toString());
        });
        assertThat(Files.readAllBytes(kept[0])).isEqualTo(key);
    }
}

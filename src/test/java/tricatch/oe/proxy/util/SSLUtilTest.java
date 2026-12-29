package tricatch.oe.proxy.util;

import io.github.tricatch.gotpache.cert.CertificateKeyPair;
import io.github.tricatch.gotpache.cert.KeyTool;
import io.github.tricatch.gotpache.cert.RootCertificateCreator;
import org.junit.jupiter.api.Test;
import tricatch.oe.proxy.cfg.Config;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SSLUtilTest {

    @Test
    void aBareFileName_isInTheWorkingDirectory() throws Exception {
        Path cert = Files.createTempFile(Path.of(""), "ssl-util-test", ".cer");
        Path key = Files.createTempFile(Path.of(""), "ssl-util-test", ".key");
        try {
            CertificateKeyPair ca = new RootCertificateCreator().generateRootCertificate("Test CA");
            new KeyTool().writeCertificate(ca.getCertificate(), ".", cert.getFileName().toString());
            new KeyTool().writePrivateKey(ca.getPrivateKey(), ".", key.getFileName().toString());
            Config config = new Config();
            config.getCa().setCert(cert.getFileName().toString());
            config.getCa().setPriKey(key.getFileName().toString());

            assertThat(SSLUtil.initializeSSLContext(config)).isNotNull();

            CertificateKeyPair other = new RootCertificateCreator().generateRootCertificate("Other CA");
            new KeyTool().writePrivateKey(other.getPrivateKey(), ".", key.getFileName().toString());
            assertThatThrownBy(() -> SSLUtil.initializeSSLContext(config)).hasMessageContaining("do not belong together");
        } finally {
            Files.deleteIfExists(cert);
            Files.deleteIfExists(key);
        }
    }

    @Test
    void aCaThatIsNotRsa_isRefused(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path store = dir.resolve("ec.p12");
        Process made = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(), "-genkeypair", "-keyalg", "EC",
                "-alias", "ca", "-dname", "CN=EC CA", "-ext", "bc=ca:true", "-storetype", "PKCS12", "-storepass", "secret", "-keystore", store.toString())
                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertThat(made.waitFor()).isZero();
        java.security.KeyStore keys = java.security.KeyStore.getInstance(store.toFile(), "secret".toCharArray());
        new KeyTool().writeCertificate((java.security.cert.X509Certificate) keys.getCertificate("ca"), dir.toString(), "ca.cer");
        new KeyTool().writePrivateKey((java.security.PrivateKey) keys.getKey("ca", "secret".toCharArray()), dir.toString(), "ca.pfx");
        Config config = new Config();
        config.getCa().setCert(dir.resolve("ca.cer").toString());
        config.getCa().setPriKey(dir.resolve("ca.pfx").toString());

        assertThatThrownBy(() -> SSLUtil.initializeSSLContext(config)).hasMessageContaining("RSA");
    }
}

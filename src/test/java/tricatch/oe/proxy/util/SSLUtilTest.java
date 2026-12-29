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
}

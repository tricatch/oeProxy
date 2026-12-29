package tricatch.oe.proxy.standalone;

import io.github.tricatch.gotpache.cert.CertificateKeyPair;
import io.github.tricatch.gotpache.cert.KeyTool;
import io.github.tricatch.gotpache.cert.RootCertificateCreator;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;

/**
 * Generates the self-signed root CA (certificate + unencrypted private key) a standalone oe-proxy
 * deployment signs its per-domain SSL certs with. Uses the exact same gotpache-keytool API an
 * embedding application's own CA generation can go through -
 * a plain RootCertificateCreator + KeyTool.writeCertificate/writePrivateKey pair - so the files this
 * CLI produces are byte-for-byte the same shape an embedding application itself writes.
 */
public class CaGenerator {

    private static final Logger logger = LoggerFactory.getLogger(CaGenerator.class);

    public static final String DEFAULT_NAME = "oeProxy Local CA";
    static final String CERT_FILE = "ca.cer";
    static final String KEY_FILE = "ca.pfx";

    /** Absolute paths of the certificate and private-key files just written. */
    public record Result(Path certPath, Path keyPath) {}

    /** The requested outDir already holds ca.cer or ca.pfx, and --force was not given. */
    public static class AlreadyExistsException extends Exception {
        public AlreadyExistsException(String message) {
            super(message);
        }
    }

    /**
     * Writes ca.cer/ca.pfx into outDir (created if missing). Refuses if either file already
     * exists unless force is true.
     */
    public Result generate(Path outDir, String name, boolean force) throws AlreadyExistsException, IOException {
        Files.createDirectories(outDir);

        Path certPath = outDir.resolve(CERT_FILE);
        Path keyPath = outDir.resolve(KEY_FILE);

        if (!force && (Files.exists(certPath) || Files.exists(keyPath))) {
            throw new AlreadyExistsException(
                    "CA already exists in " + outDir.toAbsolutePath() + " (use --force to overwrite)");
        }

        String caName = (name == null || name.isBlank()) ? DEFAULT_NAME : name;

        CertificateKeyPair rootCert;
        try {
            rootCert = new RootCertificateCreator().generateRootCertificate(escaped(caName));
        } catch (Exception e) {
            // GotpacheCertException wraps checked crypto-provider failures; surface as IOException
            // so callers only need to handle the two exception types documented above.
            throw new IOException("failed to generate root certificate: " + e.getMessage(), e);
        }

        // Both are written aside first, and the old key is kept until the new pair is in place: a key
        // and a certificate that do not belong together would only be noticed in the browser.
        Path newCert = Files.createTempFile(outDir, "ca", ".cer.new");
        Path newKey = Files.createTempFile(outDir, "ca", ".pfx.new");
        Path oldKey = outDir.resolve(newKey.getFileName().toString().replace(".new", ".old"));
        boolean onlyCopy = false; // of the old key
        try {
            KeyTool keyTool = new KeyTool();
            keyTool.writeCertificate(rootCert.getCertificate(), outDir.toString(), newCert.getFileName().toString());
            // Restricted while it is still empty: nobody else may open it before the key is in it.
            restrictToOwner(newKey);
            keyTool.writePrivateKey(rootCert.getPrivateKey(), outDir.toString(), newKey.getFileName().toString());
            publicToAll(newCert);

            boolean replaces = Files.exists(keyPath);
            if (replaces) {
                move(keyPath, oldKey);
                onlyCopy = true;
            }
            try {
                move(newKey, keyPath);
                move(newCert, certPath);
            } catch (IOException e) {
                try {
                    if (replaces) move(oldKey, keyPath);
                    else Files.deleteIfExists(keyPath);
                } catch (IOException again) {
                    e.addSuppressed(again);
                    if (!replaces) throw e;
                    throw new IOException("failed to replace the CA (" + e + "), nor could the old key be put back: rename "
                            + oldKey.toAbsolutePath() + " to " + KEY_FILE, e);
                }
                onlyCopy = false;
                throw e;
            }
            onlyCopy = false;
        } finally {
            deleteQuietly(newCert);
            deleteQuietly(newKey);
            if (!onlyCopy) deleteQuietly(oldKey);
        }

        return new Result(certPath.toAbsolutePath(), keyPath.toAbsolutePath());
    }

    /** Replaces {@code to}. Overridden by a test. */
    void move(Path from, Path to) throws IOException {
        Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
    }

    /** {@code name} as a value in a distinguished name, which RootCertificateCreator puts it into as it is. */
    private static String escaped(String name) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean edge = i == 0 || i == name.length() - 1;
            if (",+=\"\\<>;".indexOf(c) >= 0 || (c == '#' && i == 0) || (c == ' ' && edge)) b.append('\\');
            b.append(c);
        }
        return b.toString();
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            logger.warn("{} cannot be deleted: {}", file, e.toString());
        }
    }

    // A temporary file is its owner's only; the certificate is there to be handed out.
    private static void publicToAll(Path file) {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        } catch (UnsupportedOperationException ignored) {
        } catch (IOException e) {
            logger.debug("{}: {}", file, e.toString());
        }
    }

    // Mirrors tricatch.oe.hub.config.AppHome.restrictToOwner: best-effort owner-only permissions
    // on POSIX filesystems. Silently skipped on Windows (NTFS ACLs already default to the current
    // user there) and on any other filesystem without POSIX permission support.
    private static void restrictToOwner(Path file) {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
        } catch (IOException e) {
            logger.warn("{} may be readable by other users, its permissions cannot be restricted: {}", file, e.toString());
        }
    }
}

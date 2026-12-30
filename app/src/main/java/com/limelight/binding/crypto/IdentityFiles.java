package com.limelight.binding.crypto;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * The two files that hold this client's certificate and private key.
 *
 * <p>Hosts know the client by its certificate, so losing it means pairing again with every one of them.
 * Two things must therefore never be confused: files that do not exist, which is how a new
 * installation starts, and files that cannot be read right now. The second is an {@link IOException}
 * here. It used to count as the first, and a new identity was then written over the old one.
 *
 * <p>No Android types, so the tests can run it. The caller does the locking.
 */
final class IdentityFiles {

    /**
     * @param cert the certificate as PEM text
     * @param key  the private key as PKCS #8
     */
    record Contents(byte[] cert, byte[] key) {
    }

    private final Path certFile;
    private final Path keyFile;

    IdentityFiles(Path directory) {
        certFile = directory.resolve("client.crt");
        keyFile = directory.resolve("client.key");
    }

    /**
     * @return null if there is no complete identity
     * @throws IOException if there may be one that cannot be read now
     */
    Contents load() throws IOException {
        byte[] cert = read(certFile);
        byte[] key = read(keyFile);
        return cert == null || key == null ? null : new Contents(cert, key);
    }

    private static byte[] read(Path file) throws IOException {
        try {
            return Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    /**
     * Stores a new identity in place of any old one.
     *
     * <p>If this is cut short, by a power cut for example, there is no certificate and so no identity.
     * The certificate of one identity never stays with the key of another, which no host would accept.
     */
    void save(Contents contents) throws IOException {
        Files.deleteIfExists(certFile);
        write(keyFile, contents.key());
        write(certFile, contents.cert());
    }

    /**
     * Writes beside the file and moves it into place, so that it never exists with half its contents.
     *
     * <p>A stream and not a channel, which fails on an interrupted thread. The threads that poll the
     * hosts can be the first to need the identity, and leaving the screen interrupts them.
     */
    private static void write(Path file, byte[] bytes) throws IOException {
        Path temporary = file.resolveSibling(file.getFileName() + ".new");
        try (var out = new FileOutputStream(temporary.toFile())) {
            out.write(bytes);
            out.getFD().sync();
        }
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}

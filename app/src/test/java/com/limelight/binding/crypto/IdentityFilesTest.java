package com.limelight.binding.crypto;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests that this client's identity is only ever replaced when there is none. */
class IdentityFilesTest {

    private static final byte[] CERT = {1, 2, 3};
    private static final byte[] KEY = {4, 5};

    @TempDir
    Path directory;

    private IdentityFiles files;

    @BeforeEach
    void setUp() {
        files = new IdentityFiles(directory);
    }

    @Test
    @DisplayName("a new installation has no identity")
    void nothingThere() throws IOException {
        assertNull(files.load());
    }

    @Test
    @DisplayName("a saved identity is read back, and nothing else is left behind")
    void roundTrip() throws IOException {
        files.save(new IdentityFiles.Contents(CERT, KEY));

        IdentityFiles.Contents loaded = files.load();
        assertArrayEquals(CERT, loaded.cert());
        assertArrayEquals(KEY, loaded.key());
        try (var list = Files.list(directory)) {
            assertEquals(List.of("client.crt", "client.key"),
                    list.map(file -> file.getFileName().toString()).sorted().toList());
        }
    }

    @Test
    @DisplayName("the files of earlier versions are read")
    void existingFiles() throws IOException {
        Files.write(directory.resolve("client.crt"), CERT);
        Files.write(directory.resolve("client.key"), KEY);
        assertArrayEquals(CERT, files.load().cert());
    }

    @Test
    @DisplayName("half an identity is none")
    void oneMissing() throws IOException {
        Files.write(directory.resolve("client.crt"), CERT);
        assertNull(files.load());
        Files.delete(directory.resolve("client.crt"));
        Files.write(directory.resolve("client.key"), KEY);
        assertNull(files.load());
    }

    @Test
    @DisplayName("a file that exists but cannot be read is an error, not a missing one")
    void unreadable() throws IOException {
        // Reading a directory fails for every user, root included
        Files.createDirectory(directory.resolve("client.crt"));
        Files.write(directory.resolve("client.key"), KEY);
        assertThrows(IOException.class, files::load);
    }

    @Test
    @DisplayName("saving replaces both files of an old identity")
    void replaces() throws IOException {
        files.save(new IdentityFiles.Contents(new byte[] {9, 9, 9, 9, 9}, new byte[] {8}));
        files.save(new IdentityFiles.Contents(CERT, KEY));
        assertArrayEquals(CERT, files.load().cert());
        assertArrayEquals(KEY, files.load().key());
    }

    @Test
    @DisplayName("an interrupted thread saves all the same")
    void interruptedSave() throws IOException {
        Thread.currentThread().interrupt();
        try {
            files.save(new IdentityFiles.Contents(CERT, KEY));
        } finally {
            // Also clears the flag, for the reading here and for the next test
            assertTrue(Thread.interrupted());
        }
        assertArrayEquals(CERT, files.load().cert());
        assertArrayEquals(KEY, files.load().key());
    }

    @Test
    @DisplayName("a save that fails half way leaves no certificate to go with the wrong key")
    void failedSave() throws IOException {
        files.save(new IdentityFiles.Contents(CERT, KEY));
        // Something is in the way of the new key
        Files.createDirectory(directory.resolve("client.key.new"));
        assertThrows(IOException.class, () -> files.save(new IdentityFiles.Contents(CERT, KEY)));
        assertNull(files.load());
    }
}

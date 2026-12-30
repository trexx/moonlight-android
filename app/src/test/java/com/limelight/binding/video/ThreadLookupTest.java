package com.limelight.binding.video;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Tests for finding a native thread by name in a directory laid out like /proc/self/task. */
class ThreadLookupTest {

    @TempDir
    Path threads;

    private void addThread(String id, String name) throws IOException {
        Path entry = Files.createDirectory(threads.resolve(id));
        // The kernel ends the name with a newline
        Files.writeString(entry.resolve("comm"), name + "\n");
    }

    @Test
    @DisplayName("a thread is found by its whole name")
    void found() throws IOException {
        addThread("100", "ght.trexx");
        addThread("117", "VideoRecv");
        addThread("118", "VideoRecv2");
        assertEquals(117, ThreadLookup.find(threads.toFile(), "VideoRecv"));
    }

    @Test
    @DisplayName("without such a thread the answer is 0")
    void notFound() throws IOException {
        addThread("100", "VideoDec");
        assertEquals(0, ThreadLookup.find(threads.toFile(), "VideoRecv"));
        assertEquals(0, ThreadLookup.find(threads.resolve("missing").toFile(), "VideoRecv"));
    }

    @Test
    @DisplayName("a thread that ends during the search is passed over")
    void endedMeanwhile() throws IOException {
        Files.createDirectory(threads.resolve("100"));
        addThread("101", "VideoRecv");
        assertEquals(101, ThreadLookup.find(threads.toFile(), "VideoRecv"));
    }
}

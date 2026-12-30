package com.limelight.binding.video;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Finds a native thread of this process by its name, for threads that never call into Java and so cannot
 * tell us who they are.
 *
 * <p>Reads one small file per thread, so it is for setup only. Takes the directory as a parameter so that
 * the tests can run it.
 */
final class ThreadLookup {

    /** The kernel's list of this process's threads */
    static final File OWN_THREADS = new File("/proc/self/task");

    private ThreadLookup() {}

    /**
     * @param threads a directory with one entry per thread, named by its ID, with the name in "comm"
     * @param name    at most 15 characters, which is all the kernel keeps
     * @return the thread's ID, or 0 if there is none by that name
     */
    static int find(File threads, String name) {
        File[] entries = threads.listFiles();
        if (entries == null) {
            return 0;
        }

        for (File entry : entries) {
            try {
                byte[] comm = Files.readAllBytes(new File(entry, "comm").toPath());
                if (new String(comm, StandardCharsets.UTF_8).trim().equals(name)) {
                    return Integer.parseInt(entry.getName());
                }
            } catch (IOException | NumberFormatException e) {
                // The thread has ended in the meantime, or this is not one
            }
        }
        return 0;
    }
}

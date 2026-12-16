package com.limelight.nvstream.jni;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Guards the JNI boundary of {@code libmoonlight-core.so}.
 *
 * <p>moonlight-core is compiled with {@code -fvisibility=hidden} (see its Android.mk), so a C
 * function is reachable from Java only if it is declared {@code JNIEXPORT}. Neither the compiler
 * nor the linker objects when that is forgotten - the library builds, the symbol is simply not
 * exported, and the app fails with {@link UnsatisfiedLinkError} the first time the method is
 * called, which for something like a stats query may be well into a stream. Java resolves these
 * names directly rather than through {@code RegisterNatives}, so nothing at load time notices
 * either.
 *
 * <p>{@code libxow-driver.so} is built the same way and has one export, {@code JNI_OnLoad}, which
 * binds its natives through {@code RegisterNatives}; that binding is checked by the JVM at load
 * time, so only the export itself needs guarding here.
 *
 * <p>Like {@code SettingsTreeTest}, this reads source files rather than behaviour: the library
 * cannot be loaded on a JVM, so the C and Java sides are parsed as text and compared. The C files
 * are declared as a test input in app/build.gradle.kts so an edit to them reruns this test.
 */
class JniExportsTest {

    /** The Java classes whose native methods are implemented in moonlight-core. */
    private static final List<String> JAVA_CLASSES = List.of(
            "com/limelight/nvstream/jni/MoonBridge.java",
            "com/limelight/binding/audio/NativeAAudioRenderer.java");

    /**
     * moonlight-core's own C files: the JNI glue, not the vendored submodules beneath it. Listed
     * rather than globbed so that a new JNI file is a deliberate addition here too.
     */
    private static final List<String> C_FILES = List.of(
            "simplejni.c", "callbacks.c", "aaudio_renderer.c", "minisdl.c");

    // A Java native method declaration, after comments are stripped: any modifiers, then
    // `native`, the return type and the name. Anchored to the start of a line so prose cannot
    // match.
    private static final Pattern JAVA_NATIVE = Pattern.compile(
            "(?m)^\\s*(?:(?:public|private|protected|static|final|synchronized)\\s+)*"
                    + "native\\s+[\\w\\[\\]<>.]+\\s+(\\w+)\\s*\\(");

    // Any Java_* name used as a function, declaration or definition.
    private static final Pattern C_JNI_NAME = Pattern.compile("\\b(Java_\\w+)\\s*\\(");

    // A Java_* function carrying JNIEXPORT, possibly with the name on the next line, as
    // aaudio_renderer.c writes it.
    private static final Pattern C_JNI_EXPORTED = Pattern.compile(
            "JNIEXPORT\\s+\\w+\\s+JNICALL\\s+(Java_\\w+)\\s*\\(");

    @Test
    void everyJniFunctionIsExported() throws IOException {
        Set<String> named = new TreeSet<>();
        Set<String> exported = new TreeSet<>();
        for (String file : C_FILES) {
            String source = stripComments(read(new File(coreDir(), file)));
            collect(C_JNI_NAME, source, named);
            collect(C_JNI_EXPORTED, source, exported);
        }
        assertFalse(named.isEmpty(), "no Java_* functions found; has the JNI glue moved?");

        Set<String> hidden = new TreeSet<>(named);
        hidden.removeAll(exported);
        assertTrue(hidden.isEmpty(),
                "Java_* functions without JNIEXPORT are hidden by -fvisibility=hidden and will "
                        + "throw UnsatisfiedLinkError on first call: " + hidden);
    }

    @Test
    void everyNativeMethodHasAnImplementation() throws IOException {
        Set<String> expected = javaNativeSymbols();
        Set<String> exported = cExportedSymbols();

        Set<String> missing = new TreeSet<>(expected);
        missing.removeAll(exported);
        assertTrue(missing.isEmpty(),
                "native methods with no exported C implementation (UnsatisfiedLinkError on "
                        + "first call): " + missing);
    }

    @Test
    void everyExportedFunctionHasAJavaDeclaration() throws IOException {
        // The reverse direction: an exported Java_* function that no Java method declares is
        // unreachable, and because it is exported the linker's --gc-sections cannot drop it or
        // anything only it calls. Delete it instead.
        Set<String> orphaned = cExportedSymbols();
        orphaned.removeAll(javaNativeSymbols());
        assertTrue(orphaned.isEmpty(), "exported JNI functions no Java class declares: " + orphaned);
    }

    @Test
    void xowDriverExportsJniOnLoad() throws IOException {
        // libxow-driver.so is built with -fvisibility=hidden too, but binds its natives through
        // RegisterNatives rather than by name, so JNI_OnLoad is its one export. Without JNIEXPORT
        // it is hidden, System.loadLibrary still succeeds because JNI_OnLoad is optional, nothing
        // is registered, and the first call into the driver throws UnsatisfiedLinkError - for the
        // wireless dongle, when a pad connects.
        String source = stripComments(read(new File(locate("src/main/jni/xow_driver"),
                "xow_driver_jni.cpp")));
        assertTrue(Pattern.compile("JNIEXPORT\\s+jint\\s+JNICALL\\s+JNI_OnLoad\\s*\\(")
                        .matcher(source).find(),
                "JNI_OnLoad in xow_driver_jni.cpp must be declared JNIEXPORT");
    }

    @Test
    void manglingMatchesTheJniSpecification() {
        // Underscores in a class or method name are escaped as _1 by the JNI short-name rules.
        // No current native method has one, so pin the rule here rather than trusting it blind.
        assertEquals("Java_com_limelight_nvstream_jni_MoonBridge_sendMouseMove",
                jniName("com.limelight.nvstream.jni.MoonBridge", "sendMouseMove"));
        assertEquals("Java_a_b_1c_D_do_1it", jniName("a.b_c.D", "do_it"));
    }

    private static Set<String> javaNativeSymbols() throws IOException {
        Set<String> symbols = new TreeSet<>();
        for (String path : JAVA_CLASSES) {
            String source = stripComments(read(new File(javaDir(), path)));
            String className = path.substring(0, path.length() - ".java".length()).replace('/', '.');

            List<String> methods = new ArrayList<>();
            Matcher matcher = JAVA_NATIVE.matcher(source);
            while (matcher.find()) {
                methods.add(matcher.group(1));
            }
            assertFalse(methods.isEmpty(), "no native methods parsed from " + path);

            for (String method : methods) {
                // Short names only: an overloaded native would need the long, signature-suffixed
                // name in C, which this parser does not produce. Fail rather than pass on that.
                assertTrue(symbols.add(jniName(className, method)),
                        "overloaded native method " + className + "." + method
                                + " needs a long JNI name; extend this test");
            }
        }
        return symbols;
    }

    private static Set<String> cExportedSymbols() throws IOException {
        Set<String> exported = new TreeSet<>();
        for (String file : C_FILES) {
            collect(C_JNI_EXPORTED, stripComments(read(new File(coreDir(), file))), exported);
        }
        return exported;
    }

    /** The JNI short name for a native method, per the JNI specification's name-mangling rules. */
    static String jniName(String className, String method) {
        return "Java_" + escape(className).replace('.', '_') + "_" + escape(method);
    }

    private static String escape(String name) {
        // Only the escape a Java identifier here can need; $ (nested classes) and non-ASCII names
        // do not occur and would fail the comparison loudly rather than pass silently.
        return name.replace("_", "_1");
    }

    private static void collect(Pattern pattern, String source, Set<String> into) {
        Matcher matcher = pattern.matcher(source);
        while (matcher.find()) {
            into.add(matcher.group(1));
        }
    }

    /** Removes block and line comments, so commented-out code and prose cannot match. */
    private static String stripComments(String source) {
        return source.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("//[^\\n]*", "");
    }

    private static String read(File file) throws IOException {
        return Files.readString(file.toPath(), StandardCharsets.UTF_8);
    }

    private static File javaDir() {
        return locate("src/main/java");
    }

    private static File coreDir() {
        return locate("src/main/jni/moonlight-core");
    }

    // Gradle runs tests from the module directory, an IDE may run them from the repository root;
    // walk up from the working directory and accept either layout, as SettingsTreeTest does.
    private static File locate(String relative) {
        for (File dir = new File("").getAbsoluteFile(); dir != null; dir = dir.getParentFile()) {
            File candidate = new File(dir, "app/" + relative);
            if (candidate.isDirectory()) {
                return candidate;
            }
            candidate = new File(dir, relative);
            if (candidate.isDirectory()) {
                return candidate;
            }
        }
        return fail("could not locate " + relative + " from " + new File("").getAbsolutePath());
    }
}

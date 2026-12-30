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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Guards the JNI boundaries of {@code libmoonlight-core.so} and {@code libxow-driver.so}.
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
 * binds its natives through {@code RegisterNatives} from three {@code JNINativeMethod} tables.
 * Those tables fail in two ways that only a device would otherwise show. A table entry whose name
 * or signature no longer matches its Java declaration makes {@code RegisterNatives} refuse the
 * whole load, so the adapter and every cabled GIP pad stop working, not just that one method. A
 * Java {@code native} with no entry in its table loads fine and throws
 * {@link UnsatisfiedLinkError} on its first call, which for the audio and LED entry points is
 * mid-stream. Both are checked here, as are the export and the binding of every table.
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

    // The same with the return type and the parameters
    private static final Pattern C_JNI_SIGNATURE = Pattern.compile(
            "JNIEXPORT\\s+(\\w+)\\s+JNICALL\\s+(Java_\\w+)\\s*\\(([^)]*)\\)");

    /** The package the xow driver's Java side lives in, as a source path. */
    private static final String XOW_PACKAGE = "com/limelight/binding/input/driver";

    // A Java native declaration with its return type, name and parameter list, for building the
    // descriptor RegisterNatives compares against. Same anchoring as JAVA_NATIVE.
    private static final Pattern JAVA_NATIVE_SIGNATURE = Pattern.compile(
            "(?m)^\\s*(?:(?:public|private|protected|static|final|synchronized)\\s+)*"
                    + "native\\s+([\\w\\[\\]<>.]+)\\s+(\\w+)\\s*\\(([^)]*)\\)");

    // In xow_driver_jni.cpp: `constexpr const char *DONGLE_CLASS = "com/.../XboxWirelessDongle";`
    private static final Pattern XOW_CLASS_CONSTANT = Pattern.compile(
            "const\\s+char\\s*\\*\\s*(\\w+_CLASS)\\s*=\\s*\"([\\w/]+)\"\\s*;");

    // `const JNINativeMethod NAME[] = { ... };`, capturing the name and the body
    private static final Pattern XOW_TABLE = Pattern.compile(
            "JNINativeMethod\\s+(\\w+)\\s*\\[\\s*]\\s*=\\s*\\{(.*?)}\\s*;", Pattern.DOTALL);

    // `{"setLedNative", "(JII)Z", (void *) setLedNative},`: the name and the descriptor
    private static final Pattern XOW_TABLE_ENTRY = Pattern.compile(
            "\\{\\s*\"(\\w+)\"\\s*,\\s*\"([^\"]+)\"\\s*,");

    // `bind(env, CONTROLLER_CLASS, CONTROLLER_METHODS, ...)`: which table goes to which class
    private static final Pattern XOW_BIND = Pattern.compile(
            "\\bbind\\s*\\(\\s*env\\s*,\\s*(\\w+_CLASS)\\s*,\\s*(\\w+)\\s*,");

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
    void everyNativeMethodHasTheTypesOfItsImplementation() throws IOException {
        // The name is all that is looked up, so a type changed on one side only still loads. C then
        // takes a String for a byte[], or an int for half of a long, and crashes or reads garbage.
        Map<String, String> implementations = new TreeMap<>();
        for (String file : C_FILES) {
            Matcher matcher = C_JNI_SIGNATURE.matcher(stripComments(read(new File(coreDir(), file))));
            while (matcher.find()) {
                implementations.put(matcher.group(2), cDescriptor(matcher.group(1), matcher.group(3)));
            }
        }

        Map<String, String> declarations = new TreeMap<>();
        for (String path : JAVA_CLASSES) {
            String className = path.substring(0, path.length() - ".java".length()).replace('/', '.');
            javaNatives(stripComments(read(new File(javaDir(), path)))).forEach((method, descriptor) ->
                    declarations.put(jniName(className, method), descriptor));
        }
        assertFalse(declarations.isEmpty(), "no native methods parsed");
        assertEquals(declarations, implementations);
    }

    @Test
    void cSignaturesAreReadAsDescriptors() {
        assertEquals("([B)V", cDescriptor("void", "JNIEnv *env, jclass clazz, jbyteArray text"));
        assertEquals("(JLjava/lang/String;Z)[J",
                cDescriptor("jlongArray", "JNIEnv* env, jobject thiz,\n  jlong handle, jstring s, jboolean b"));
        assertEquals("()I", cDescriptor("jint", "JNIEnv *env, jclass clazz"));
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
    void xowDriverBindsEveryDriverClassWithNatives() throws IOException {
        // A class whose natives sit in a table that JNI_OnLoad never passes to bind() loads
        // without complaint and fails on its first native call. Every driver class that declares
        // a native must therefore be one JNI_OnLoad binds.
        Set<String> bound = xowBindings().keySet();
        assertFalse(bound.isEmpty(), "no bind() calls parsed from xow_driver_jni.cpp");

        Set<String> declaring = new TreeSet<>();
        File[] files = new File(javaDir(), XOW_PACKAGE)
                .listFiles((dir, name) -> name.endsWith(".java"));
        assertTrue(files != null && files.length > 0, "no Java files in " + XOW_PACKAGE);
        for (File file : files) {
            if (!javaNatives(stripComments(read(file))).isEmpty()) {
                String name = file.getName();
                declaring.add(XOW_PACKAGE + "/"
                        + name.substring(0, name.length() - ".java".length()));
            }
        }

        assertEquals(declaring, new TreeSet<>(bound),
                "driver classes declaring natives must be exactly the classes JNI_OnLoad binds");
    }

    @Test
    void xowDriverTablesMatchTheJavaDeclarations() throws IOException {
        // Compared as name -> descriptor maps, so one assertion per class covers all three ways a
        // table drifts: a Java native with no entry (UnsatisfiedLinkError on first call), an entry
        // with no Java native, and a descriptor that no longer matches (both of which make
        // RegisterNatives refuse the whole library load).
        Map<String, Map<String, String>> bindings = xowBindings();
        for (Map.Entry<String, Map<String, String>> binding : bindings.entrySet()) {
            String javaClass = binding.getKey();
            Map<String, String> declared = javaNatives(
                    stripComments(read(new File(javaDir(), javaClass + ".java"))));
            assertEquals(new TreeMap<>(declared), new TreeMap<>(binding.getValue()),
                    "xow_driver_jni.cpp's table for " + javaClass
                            + " does not match its native declarations (name -> descriptor)");
        }
    }

    @Test
    void descriptorsFollowTheJniSpecification() {
        // Pin the type mapping the comparison above relies on, using entries the driver has.
        assertEquals("(JII)Z", javaNatives(
                "native boolean setLedNative(long handle, int pattern, int brightness);")
                .get("setLedNative"));
        assertEquals("(J[SI)V", javaNatives(
                "native void queueAudioNative(long handle, short[] samples, int count);")
                .get("queueAudioNative"));
        assertEquals("(JLjava/lang/String;)Z", javaNatives(
                "private native boolean startDriver(long handle, String fwPath);")
                .get("startDriver"));
        assertEquals("(J)[I", javaNatives("native int[] audioStatsNative(long handle);")
                .get("audioStatsNative"));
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

    /**
     * The xow driver's registrations, read from xow_driver_jni.cpp: for each class JNI_OnLoad
     * binds, the method name to descriptor map of the table bound to it. Follows the file's own
     * indirection - the class constant, the table, and the bind() call pairing them - so a table
     * bound to the wrong class is compared against that class and fails.
     */
    private static Map<String, Map<String, String>> xowBindings() throws IOException {
        String source = stripComments(read(new File(locate("src/main/jni/xow_driver"),
                "xow_driver_jni.cpp")));

        Map<String, String> classes = new LinkedHashMap<>();
        Matcher constant = XOW_CLASS_CONSTANT.matcher(source);
        while (constant.find()) {
            classes.put(constant.group(1), constant.group(2));
        }

        Map<String, Map<String, String>> tables = new LinkedHashMap<>();
        Matcher table = XOW_TABLE.matcher(source);
        while (table.find()) {
            Map<String, String> entries = new LinkedHashMap<>();
            Matcher entry = XOW_TABLE_ENTRY.matcher(table.group(2));
            while (entry.find()) {
                assertTrue(entries.put(entry.group(1), entry.group(2)) == null,
                        "duplicate entry " + entry.group(1) + " in " + table.group(1));
            }
            assertFalse(entries.isEmpty(), "no entries parsed from " + table.group(1));
            tables.put(table.group(1), entries);
        }

        Map<String, Map<String, String>> bindings = new LinkedHashMap<>();
        Matcher bind = XOW_BIND.matcher(source);
        while (bind.find()) {
            String javaClass = classes.get(bind.group(1));
            Map<String, String> entries = tables.get(bind.group(2));
            assertTrue(javaClass != null, "bind() names unknown class constant " + bind.group(1));
            assertTrue(entries != null, "bind() names unknown table " + bind.group(2));
            assertTrue(bindings.put(javaClass, entries) == null, javaClass + " is bound twice");
        }

        // A table nothing binds is dead, and almost certainly a bind() call that was lost
        Set<String> unbound = new TreeSet<>(tables.keySet());
        Matcher bound = XOW_BIND.matcher(source);
        while (bound.find()) {
            unbound.remove(bound.group(2));
        }
        assertTrue(unbound.isEmpty(), "JNINativeMethod tables JNI_OnLoad never binds: " + unbound);

        return bindings;
    }

    /** A Java source's native methods, as name to JNI descriptor. Overloads fail the test. */
    static Map<String, String> javaNatives(String source) {
        Map<String, String> natives = new LinkedHashMap<>();
        Matcher matcher = JAVA_NATIVE_SIGNATURE.matcher(source);
        while (matcher.find()) {
            StringBuilder descriptor = new StringBuilder("(");
            String parameters = matcher.group(3).trim();
            if (!parameters.isEmpty()) {
                for (String parameter : parameters.split(",")) {
                    // "final short[] samples" -> "short[]": the type is the second-last token
                    String[] tokens = parameter.trim().split("\\s+");
                    descriptor.append(descriptorOf(tokens[tokens.length - 2]));
                }
            }
            descriptor.append(')').append(descriptorOf(matcher.group(1)));

            assertTrue(natives.put(matcher.group(2), descriptor.toString()) == null,
                    "overloaded native method " + matcher.group(2) + "; extend this test");
        }
        return natives;
    }

    /**
     * The JNI type descriptor for a Java type as written in source. Only the types the driver's
     * natives use, and String; anything else fails rather than guessing, since a guess that
     * happened to match would hide the very mismatch this test exists for.
     */
    private static String descriptorOf(String type) {
        if (type.endsWith("[]")) {
            return "[" + descriptorOf(type.substring(0, type.length() - 2));
        }
        return switch (type) {
            case "void" -> "V";
            case "boolean" -> "Z";
            case "byte" -> "B";
            case "char" -> "C";
            case "short" -> "S";
            case "int" -> "I";
            case "long" -> "J";
            case "float" -> "F";
            case "double" -> "D";
            case "String" -> "Ljava/lang/String;";
            default -> fail("no descriptor mapping for Java type " + type + "; extend this test");
        };
    }

    /** The descriptor that a JNI function in C implements, from its return type and parameter list. */
    static String cDescriptor(String returnType, String parameters) {
        String[] declarations = parameters.split(",");
        StringBuilder descriptor = new StringBuilder("(");
        // The first two are the environment and the class or object
        for (int i = 2; i < declarations.length; i++) {
            descriptor.append(descriptorOfC(declarations[i].trim().split("\\s+")[0]));
        }
        return descriptor.append(')').append(descriptorOfC(returnType)).toString();
    }

    private static String descriptorOfC(String type) {
        if (type.endsWith("Array")) {
            return "[" + descriptorOfC(type.substring(0, type.length() - "Array".length()));
        }
        return switch (type) {
            case "void" -> "V";
            case "jstring" -> "Ljava/lang/String;";
            case "jboolean", "jbyte", "jchar", "jshort", "jint", "jlong", "jfloat", "jdouble" ->
                    descriptorOf(type.substring(1));
            default -> fail("no descriptor mapping for JNI type " + type + "; extend this test");
        };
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

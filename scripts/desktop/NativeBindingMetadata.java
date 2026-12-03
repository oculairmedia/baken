import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/**
 * Writes the desktop native image's reachability metadata for the native bindings whose shape the
 * agent only sees when a path runs: every JNA Structure, Callback and Library type in the UniFFI
 * bindings (Iroh's computer.iroh, the Rust core's com.letta.mobile.core.ffi), and every class of
 * Automerge's JNI surface (org.automerge). A native path the tracing walk never took (an Iroh path
 * event only fires on a live connection; a notebook is created only for a new conversation) then
 * still finds its constructors, fields and methods.
 *
 * Usage: java NativeBindingMetadata.java OUTPUT.json CLASSPATH_ENTRY...
 * The classpath must hold the bindings, JNA and Automerge. Run by the desktop build
 * (generateNativeBindingMetadata) before nativeImageCompile, so new UniFFI types are covered
 * without a re-trace.
 */
public class NativeBindingMetadata {
    private static final String[] UNIFFI_PACKAGES = {"computer.iroh.", "com.letta.mobile.core.ffi."};
    private static final String AUTOMERGE_PACKAGE = "org.automerge.";

    public static void main(String[] args) throws Exception {
        Path output = Path.of(args[0]);
        List<URL> urls = new ArrayList<>();
        List<File> roots = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            File root = new File(args[i]);
            if (!root.exists()) continue;
            roots.add(root);
            urls.add(root.toURI().toURL());
        }
        try (URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]), null)) {
            Class<?> structure = loader.loadClass("com.sun.jna.Structure");
            Class<?> callback = loader.loadClass("com.sun.jna.Callback");
            Class<?> library = loader.loadClass("com.sun.jna.Library");
            TreeMap<String, String> reflection = new TreeMap<>();
            TreeMap<String, String> proxies = new TreeMap<>();
            for (File root : roots) {
                for (String name : classNames(root)) {
                    boolean uniffi = startsWithAny(name, UNIFFI_PACKAGES);
                    boolean automerge = name.startsWith(AUTOMERGE_PACKAGE);
                    if (!uniffi && !automerge) continue;
                    Class<?> type;
                    try {
                        type = Class.forName(name, false, loader);
                    } catch (Throwable unloadable) {
                        continue;
                    }
                    if (automerge) {
                        reflection.put(name, entry(name, true, true).replace("\n        }", ",\n            \"unsafeAllocated\": true\n        }"));
                    } else if (structure.isAssignableFrom(type)) {
                        reflection.put(name, entry(name, false, false));
                    } else if (callback.isAssignableFrom(type)) {
                        reflection.put(name, entry(name, true, true));
                    } else if (library.isAssignableFrom(type) && type.isInterface()) {
                        reflection.put(name, entry(name, true, false));
                        proxies.put(name, "        {\n            \"type\": {\n                \"proxy\": [\n                    \""
                            + name + "\"\n                ]\n            }\n        }");
                    }
                }
            }
            List<String> entries = new ArrayList<>(reflection.values());
            entries.addAll(proxies.values());
            String json = "{\n    \"reflection\": [\n" + String.join(",\n", entries) + "\n    ]\n}\n";
            Files.createDirectories(output.getParent());
            Files.writeString(output, json, StandardCharsets.UTF_8);
            System.out.println("NativeBindingMetadata: " + reflection.size() + " types, " + proxies.size() + " proxies -> " + output);
        }
    }

    private static String entry(String name, boolean methods, boolean jni) {
        StringBuilder out = new StringBuilder();
        out.append("        {\n            \"type\": \"").append(name).append("\",\n");
        out.append("            \"allDeclaredFields\": true,\n");
        out.append("            \"allPublicFields\": true,\n");
        out.append("            \"allDeclaredConstructors\": true,\n");
        out.append("            \"allPublicConstructors\": true");
        if (methods) out.append(",\n            \"allDeclaredMethods\": true,\n            \"allPublicMethods\": true");
        if (jni) out.append(",\n            \"jniAccessible\": true");
        out.append("\n        }");
        return out.toString();
    }

    private static boolean startsWithAny(String name, String[] prefixes) {
        for (String prefix : prefixes) if (name.startsWith(prefix)) return true;
        return false;
    }

    private static List<String> classNames(File root) throws IOException {
        List<String> names = new ArrayList<>();
        if (root.isDirectory()) {
            Path base = root.toPath();
            try (Stream<Path> files = Files.walk(base)) {
                files.filter(p -> p.toString().endsWith(".class")).forEach(p -> names.add(className(base.relativize(p).toString())));
            }
        } else if (root.getName().endsWith(".jar")) {
            try (JarFile jar = new JarFile(root)) {
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    String entry = entries.nextElement().getName();
                    if (entry.endsWith(".class") && !entry.startsWith("META-INF/")) names.add(className(entry));
                }
            }
        }
        return names;
    }

    private static String className(String path) {
        return path.substring(0, path.length() - ".class".length()).replace('\\', '/').replace('/', '.');
    }
}

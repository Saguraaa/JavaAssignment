import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.jar.*;
import java.util.stream.Stream;
import javax.tools.ToolProvider;

/** Run from the project root with JDK 21+ using java Build.java [test|package]. */
public class Build {
    private static final Path OUTPUT = Path.of("build");
    private static final String GSON = "com/google/code/gson/gson/2.13.2/gson-2.13.2.jar";
    private static final String SHA256 = "dd0ce1b55a3ed2080cb70f9c655850cda86c206862310009dcb5e5c95265a5e0";

    /** 编译项目，按需运行测试，再将程序、资源和依赖打包成可执行 JAR。 */
    public static void main(String[] args) throws Exception {
        String mode = args.length == 0 ? "test" : args[0];
        if (!List.of("test", "package").contains(mode)) {
            throw new IllegalArgumentException("Usage: java Build.java [test|package]");
        }
        Files.createDirectories(OUTPUT);
        Path gson = dependency();
        // Different invocations do not share class files, even while other modules are being built.
        Path work = Files.createTempDirectory(OUTPUT, "compile-");
        try {
            Path classes = Files.createDirectory(work.resolve("main"));
            compile(files(Path.of("src/main/java"), ".java"), classes, gson.toString());
            if (mode.equals("test")) {
                Path tests = Files.createDirectory(work.resolve("tests"));
                List<Path> sources = files(Path.of("src/test/java"), ".java");
                String cp = classes + File.pathSeparator + gson + File.pathSeparator + "src/main/resources";
                compile(sources, tests, cp);
                runTests(sources, tests + File.pathSeparator + cp);
            }
            Path artifact = work.resolve("java-review.jar");
            try (var out = new JarOutputStream(Files.newOutputStream(artifact), manifest())) {
                addFiles(out, classes);
                addFiles(out, Path.of("src/main/resources"));
                try (var dep = new JarFile(gson.toFile())) {
                    for (JarEntry entry : Collections.list(dep.entries())) {
                        if (entry.isDirectory() || !entry.getName().startsWith("com/google/gson/")) continue;
                        out.putNextEntry(new JarEntry(entry.getName()));
                        try (InputStream in = dep.getInputStream(entry)) { in.transferTo(out); }
                        out.closeEntry();
                    }
                }
            }
            Files.move(artifact, OUTPUT.resolve("java-review.jar"), StandardCopyOption.REPLACE_EXISTING);
            System.out.println("Built build/java-review.jar");
        } finally {
            try (Stream<Path> paths = Files.walk(work)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }

    /** 优先使用本地 Gson，缺失时下载并在编译前核对文件摘要。 */
    private static Path dependency() throws Exception {
        Path cached = Path.of(System.getProperty("user.home"), ".m2", "repository", GSON);
        Path file = Files.isRegularFile(cached) ? cached : OUTPUT.resolve("gson-2.13.2.jar");
        byte[] bytes;
        if (Files.isRegularFile(file)) {
            bytes = Files.readAllBytes(file);
        } else {
            var connection = URI.create("https://repo.maven.apache.org/maven2/" + GSON).toURL().openConnection();
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(30000);
            try (var input = connection.getInputStream()) { bytes = input.readAllBytes(); }
        }
        String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        if (!actual.equals(SHA256)) throw new IOException("Gson SHA-256 mismatch: " + file);
        if (!Files.exists(file)) Files.write(file, bytes, StandardOpenOption.CREATE_NEW);
        return file;
    }

    private static List<Path> files(Path root, String suffix) throws IOException {
        if (!Files.isDirectory(root)) return List.of();
        try (var paths = Files.walk(root)) {
            return paths.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> p.toString().endsWith(suffix)).sorted().toList();
        }
    }

    private static void compile(List<Path> files, Path out, String cp) {
        if (files.isEmpty()) throw new IllegalStateException("No sources for " + out);
        var args = new ArrayList<>(List.of("--release", "21", "-encoding", "UTF-8", "-proc:none",
                "-cp", cp, "-d", out.toString()));
        files.forEach(p -> args.add(p.toString()));
        if (ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)) != 0) {
            throw new IllegalStateException("Compilation failed");
        }
    }

    /** 在独立进程中运行各测试类，隔离本机的模型和审查配置。 */
    private static void runTests(List<Path> files, String cp) throws Exception {
        int count = 0;
        for (Path test : files) {
            if (!test.toString().endsWith("Test.java")) continue;
            String name = Path.of("src/test/java").relativize(test).toString()
                    .replace(File.separatorChar, '.').replaceFirst("\\.java$", "");
            var command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-ea", "-Dfile.encoding=UTF-8", "-cp", cp, name);
            command.environment().keySet().removeIf(k -> k.startsWith("DEEPSEEK_") || k.startsWith("REVIEW_"));
            Process child = command.inheritIO().start();
            if (!child.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) {
                child.destroyForcibly().waitFor();
                throw new IllegalStateException("Test timeout: " + name);
            }
            if (child.exitValue() != 0) throw new IllegalStateException("Test failed: " + name);
            System.out.println("PASS " + name);
            count++;
        }
        if (count == 0) throw new IllegalStateException("No *Test.java tests found");
        System.out.println("Passed " + count + " test suites");
    }

    private static Manifest manifest() {
        Manifest m = new Manifest();
        m.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        m.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "review.Main");
        return m;
    }

    private static void addFiles(JarOutputStream out, Path root) throws IOException {
        for (Path path : files(root, "")) {
            out.putNextEntry(new JarEntry(root.relativize(path).toString().replace(File.separatorChar, '/')));
            Files.copy(path, out);
            out.closeEntry();
        }
    }
}

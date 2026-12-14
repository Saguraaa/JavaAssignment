package review.api;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

public record SourceSnapshot(String version, List<SourceFile> files) {
    public SourceSnapshot {
        files = List.copyOf(files);
        if (files.stream().noneMatch(file -> file.role() == SourceFile.Role.TARGET)) {
            throw new IllegalArgumentException("At least one TARGET file is required");
        }
        var paths = new HashSet<String>();
        for (SourceFile file : files) {
            if (!paths.add(file.path())) {
                throw new IllegalArgumentException("Duplicate file path: " + file.path());
            }
        }
        String computed = versionOf(files);
        if (version != null && !computed.equals(version)) {
            throw new IllegalArgumentException("Snapshot version does not match the source files");
        }
        version = computed;
    }

    public static SourceSnapshot capture(List<SourceFile> files) {
        return new SourceSnapshot(null, files);
    }

    public SourceFile requireFile(String path) {
        String normalized = SourceFile.normalizePath(path);
        return files.stream().filter(file -> file.path().equals(normalized)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("File is not in this submission: " + normalized));
    }

    public void validate(SourceLocation location, boolean targetOnly) {
        Objects.requireNonNull(location, "location");
        SourceFile file = requireFile(location.path());
        if (targetOnly && file.role() != SourceFile.Role.TARGET) {
            throw new IllegalArgumentException("Primary locations must belong to TARGET files");
        }
        if (location.endLine() > file.lineCount()) {
            throw new IllegalArgumentException("Line range exceeds the submitted source: " + location.path());
        }
    }

    private static String versionOf(List<SourceFile> files) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (SourceFile file : files.stream().sorted(Comparator.comparing(SourceFile::path)).toList()) {
                add(digest, file.path());
                add(digest, file.role().name());
                add(digest, file.content());
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    private static void add(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }
}

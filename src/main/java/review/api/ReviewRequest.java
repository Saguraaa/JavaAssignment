package review.api;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;

public record ReviewRequest(List<SourceFile> files, Origin origin, List<DiffFile> changes) {
    public enum Origin { WEB, IDE, GITHUB, API }

    public record DiffFile(String path, String unifiedDiff) {
        public DiffFile {
            path = SourceFile.normalizePath(path);
            if (unifiedDiff == null || unifiedDiff.isBlank()) {
                throw new IllegalArgumentException("A changed file requires its unified diff");
            }
        }
    }

    public ReviewRequest {
        SourceSnapshot snapshot = SourceSnapshot.capture(files);
        files = snapshot.files();
        origin = origin == null ? Origin.API : origin;
        changes = changes == null ? List.of() : List.copyOf(changes);
        if (origin != Origin.GITHUB && !changes.isEmpty()) {
            throw new IllegalArgumentException("Diffs require GITHUB origin");
        }
        if (origin == Origin.GITHUB) {
            var seen = new HashSet<String>();
            for (DiffFile change : changes) {
                if (snapshot.requireFile(change.path()).role() != SourceFile.Role.TARGET
                        || !seen.add(change.path())) {
                    throw new IllegalArgumentException("Each GitHub diff must identify a unique TARGET");
                }
            }
            long targets = files.stream().filter(file -> file.role() == SourceFile.Role.TARGET).count();
            if (seen.size() != targets) {
                throw new IllegalArgumentException("A GitHub review requires a diff for every TARGET");
            }
        }
    }

    public ReviewRequest(List<SourceFile> files) {
        this(files, Origin.API, List.of());
    }

    public SourceSnapshot snapshot() {
        return SourceSnapshot.capture(files);
    }
}

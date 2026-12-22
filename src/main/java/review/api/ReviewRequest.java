package review.api;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** 各入口统一提交的审查请求，包含待审材料及其来源，只有 GitHub 请求携带变更差异。 */
public record ReviewRequest(List<SourceFile> files, Origin origin, List<DiffFile> changes) {
    /** 审查请求的来源。 */
    public enum Origin {
        WEB,    // 浏览器工作台
        IDE,    // IDE 外部工具提交的当前文件
        GITHUB, // 携带变更差异的拉取请求
        API     // 直接调用接口，未指定来源时默认使用
    }

    /** 单个目标文件的统一格式差异，供专家判断本次变更是否引入或加重了问题。 */
    public record DiffFile(String path, String unifiedDiff) {
        public DiffFile {
            path = SourceFile.normalizePath(path);
            if (unifiedDiff == null || unifiedDiff.isBlank()) {
                throw new IllegalArgumentException("A changed file requires its unified diff");
            }
        }
    }

    /** 核对提交文件，确保 GitHub 审查中的每个目标文件都有唯一对应的差异。 */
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

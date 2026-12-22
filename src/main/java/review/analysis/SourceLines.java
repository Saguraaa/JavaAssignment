package review.analysis;

import java.util.ArrayList;
import java.util.Arrays;

import review.api.SourceFile;
import review.api.SourceLocation;

final class SourceLines {
    private final SourceFile file;
    // 每行首字符的偏移量，用于在字符位置和行号之间转换。
    private final int[] starts;

    SourceLines(SourceFile file) {
        this.file = file;
        String source = file.content();
        var positions = new ArrayList<Integer>();
        positions.add(0);
        for (int index = 0; index < source.length(); index++) {
            char character = source.charAt(index);
            if (character == '\r' && index + 1 < source.length() && source.charAt(index + 1) == '\n') {
                index++;
            }
            if (character == '\r' || character == '\n') {
                positions.add(index + 1);
            }
        }
        starts = positions.stream().mapToInt(Integer::intValue).toArray();
    }

    int count() {
        return starts.length;
    }

    int start(int line) {
        return starts[line - 1];
    }

    int after(int line) {
        return line < count() ? start(line + 1) : file.content().length();
    }

    String terminator(int line) {
        if (line == count()) {
            return "";
        }
        int end = after(line);
        String source = file.content();
        if (end - start(line) >= 2 && source.charAt(end - 2) == '\r' && source.charAt(end - 1) == '\n') {
            return "\r\n";
        }
        return source.substring(end - 1, end);
    }

    String slice(int first, int last) {
        return file.content().substring(start(first), after(last) - terminator(last).length());
    }

    int lineAt(int offset) {
        int found = Arrays.binarySearch(starts, offset);
        return found >= 0 ? found + 1 : -found - 1;
    }

    SourceLocation location(int firstOffset, int lastOffset) {
        return new SourceLocation(file.path(), lineAt(firstOffset), lineAt(lastOffset));
    }
}

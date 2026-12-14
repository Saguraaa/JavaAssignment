package review.engine;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;

import review.api.FixValidator.Replacement;
import review.api.ReviewReport.Agent;
import review.api.ReviewReport.Impact;
import review.api.ReviewReport.RelatedLocation;
import review.api.ReviewReport.Severity;
import review.api.ReviewRequest;
import review.api.SourceLocation;
import review.api.SourceSnapshot;
import review.api.StaticAnalyzer.Analysis;
import review.api.StaticAnalyzer.Resolution;

final class ReviewEvidence {
    record Quote(SourceLocation location, String quote, String relationship) {
        RelatedLocation asRelated() {
            return new RelatedLocation(location, relationship);
        }
    }

    record Candidate(Agent agent, Severity severity, String title, String explanation, SourceLocation primary,
                     List<Quote> evidence, String issueKey, String recommendation, Replacement replacement,
                     Impact impact) { }

    record Concern(Agent agent, SourceLocation location, String knownFacts,
                   String missingEvidence, String suggestedEvidence) { }

    record Objection(Agent agent, SourceLocation primary, String issueKey, String recommendation,
                     List<Quote> evidence) { }

    record Output(List<Candidate> findings, List<Concern> concerns, List<Objection> objections) {
        static Output empty() {
            return new Output(List.of(), List.of(), List.of());
        }
    }

    static final class Visibility {
        private record VisibleSource(SourceLocation range, String content) { }
        private final Set<String> fullPaths;
        private final Map<String, List<VisibleSource>> toolSources = new LinkedHashMap<>();

        Visibility(List<String> fullPaths) {
            this.fullPaths = Set.copyOf(fullPaths);
        }

        void record(SourceLocation range, String content) {
            toolSources.computeIfAbsent(range.path(), unused -> new ArrayList<>())
                    .add(new VisibleSource(range, normalizeLines(content).strip()));
        }

        void record(Quote quote) {
            record(quote.location(), quote.quote());
        }

        boolean shows(Quote quote) {
            return fullPaths.contains(quote.location().path())
                    || toolSources.getOrDefault(quote.location().path(), List.of()).stream()
                    .anyMatch(source -> source.range().startLine() <= quote.location().startLine()
                            && source.range().endLine() >= quote.location().endLine()
                            && source.content().contains(normalizeLines(quote.quote()).strip()));
        }
    }

    private static final Pattern HUNK = Pattern.compile("^@@ -\\d+(?:,\\d+)? \\+(\\d+)(?:,(\\d+))? @@.*$");
    private final SourceSnapshot snapshot;
    private final Map<String, List<String>> lines = new LinkedHashMap<>();
    private final Map<String, Set<Integer>> changes = new LinkedHashMap<>();
    private final Analysis analysis;
    private final boolean github;

    ReviewEvidence(ReviewRequest request, SourceSnapshot snapshot, Analysis analysis) {
        this.snapshot = snapshot;
        this.analysis = analysis;
        github = request.origin() == ReviewRequest.Origin.GITHUB;
        snapshot.files().forEach(file -> lines.put(file.path(), List.of(normalizeLines(file.content()).split("\n", -1))));
        request.changes().forEach(change -> changes.put(change.path(), changedLines(change.path(), change.unifiedDiff())));
    }

    Output parseExpert(String json, Agent agent, List<String> targets, Visibility visibility) {
        JsonObject root = object(json);
        JsonArray findings = array(root, "findings", true);
        JsonArray unverified = array(root, "unverified", true);
        JsonArray objections = array(root, "objections", false);
        List<Candidate> candidates = new ArrayList<>();
        List<Concern> concerns = new ArrayList<>();
        List<Objection> disputes = new ArrayList<>();
        for (JsonElement entry : findings) {
            JsonObject item = entry.getAsJsonObject();
            SourceLocation primary = location(item, "primary");
            String title = required(item, "title");
            String explanation = required(item, "explanation");
            Severity severity = Severity.valueOf(required(item, "severity"));
            List<Quote> evidence = readQuotes(item, visibility);
            if (!validPrimary(primary, targets) || !hasPrimaryEvidence(primary, evidence)) {
                continue;
            }
            Impact impact = Impact.GENERAL;
            if (github) {
                String claimed = optional(item, "impact");
                if ("HISTORICAL".equals(claimed)) {
                    continue;
                }
                if (!("INTRODUCED".equals(claimed) || "WORSENED".equals(claimed))
                        || !provenImpact(item, primary, visibility)) {
                    concerns.add(new Concern(agent, primary, explanation,
                            "The submitted evidence does not establish that the change introduced or worsened this issue.",
                            "Supply the causal diff line and the affected call path or before-and-after behavior."));
                    continue;
                }
                impact = Impact.valueOf(claimed);
            }
            candidates.add(new Candidate(agent, severity, title, explanation, primary, evidence,
                    key(optional(item, "issueKey"), title), optional(item, "recommendation"),
                    replacement(item, primary), impact));
        }
        for (JsonElement entry : unverified) {
            JsonObject item = entry.getAsJsonObject();
            SourceLocation location = location(item, "location");
            if (validPrimary(location, targets) && hasPrimaryEvidence(location, readQuotes(item, visibility))) {
                concerns.add(new Concern(agent, location, required(item, "knownFacts"),
                        required(item, "missingEvidence"), required(item, "suggestedEvidence")));
            }
        }
        for (JsonElement entry : objections) {
            JsonObject item = entry.getAsJsonObject();
            SourceLocation location = location(item, "primary");
            List<Quote> evidence = readQuotes(item, visibility);
            if (validPrimary(location, targets) && hasPrimaryEvidence(location, evidence)) {
                disputes.add(new Objection(agent, location, key(required(item, "issueKey"), ""),
                        required(item, "recommendation"), evidence));
            }
        }
        return new Output(List.copyOf(candidates), List.copyOf(concerns), List.copyOf(disputes));
    }

    List<Quote> readQuotes(JsonObject item, Visibility visibility) {
        List<Quote> result = new ArrayList<>();
        for (JsonElement entry : array(item, "evidence", false)) {
            JsonObject evidence = entry.getAsJsonObject();
            Quote quote = new Quote(location(evidence, "location"), required(evidence, "quote"),
                    required(evidence, "relationship"));
            if (matchesSnapshot(quote) && visibility.shows(quote)) {
                result.add(quote);
            }
        }
        return result.stream().distinct().toList();
    }

    private boolean provenImpact(JsonObject item, SourceLocation primary, Visibility visibility) {
        if (!item.has("change") || item.get("change").isJsonNull()) {
            return false;
        }
        JsonObject change = item.getAsJsonObject("change");
        Quote quote = new Quote(location(change, "location"), required(change, "quote"), required(change, "reason"));
        Set<Integer> changed = changes.get(quote.location().path());
        return changed != null && quote.location().startLine() == quote.location().endLine()
                && changed.contains(quote.location().startLine()) && matchesSnapshot(quote) && visibility.shows(quote)
                && (overlaps(primary, quote.location()) || connected(primary, quote.location()));
    }

    private boolean connected(SourceLocation primary, SourceLocation change) {
        return analysis.files().values().stream().flatMap(file -> file.calls().stream())
                .filter(call -> call.resolution() == Resolution.CONFIRMED)
                .anyMatch(call -> (overlaps(call.location(), primary) && overlaps(call.declaration(), change))
                        || (overlaps(call.location(), change) && overlaps(call.declaration(), primary)));
    }

    private Set<Integer> changedLines(String path, String diff) {
        Set<Integer> result = new HashSet<>();
        Set<Integer> pending = new HashSet<>();
        List<String> source = lines.get(path);
        int cursor = -1;
        int remaining = 0;
        boolean deletion = false;
        boolean valid = false;
        for (String line : normalizeLines(diff).split("\n")) {
            var hunk = HUNK.matcher(line);
            if (hunk.matches()) {
                if (valid && remaining == 0) {
                    result.addAll(pending);
                }
                pending.clear();
                try {
                    cursor = Integer.parseInt(hunk.group(1));
                    remaining = hunk.group(2) == null ? 1 : Integer.parseInt(hunk.group(2));
                    valid = cursor <= source.size() && (cursor >= 1 || remaining == 0);
                } catch (NumberFormatException exception) {
                    valid = false;
                }
                deletion = false;
                continue;
            }
            if (!valid || line.isEmpty() || line.startsWith("\\")) {
                continue;
            }
            char marker = line.charAt(0);
            if (marker == '-') {
                deletion = true;
            } else if (marker == '+' || marker == ' ') {
                if (remaining < 1 || cursor < 1 || cursor > source.size()
                        || !source.get(cursor - 1).equals(line.substring(1))) {
                    valid = false;
                    continue;
                }
                if (marker == '+' || deletion) {
                    pending.add(cursor);
                }
                deletion = false;
                cursor++;
                remaining--;
            } else {
                valid = false;
            }
        }
        if (valid && remaining == 0) {
            result.addAll(pending);
        }
        return result;
    }

    private boolean validPrimary(SourceLocation location, List<String> targets) {
        return targets.contains(location.path()) && valid(location, true);
    }

    private boolean valid(SourceLocation location, boolean targetOnly) {
        try {
            snapshot.validate(location, targetOnly);
            return true;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    private boolean matchesSnapshot(Quote quote) {
        SourceLocation location = quote.location();
        if (!valid(location, false)) {
            return false;
        }
        String source = String.join("\n", lines.get(location.path()).subList(location.startLine() - 1,
                location.endLine()));
        String needle = normalizeLines(quote.quote()).strip();
        // A claimed multi-line citation must cover every cited line.
        return !needle.isEmpty() && needle.split("\n", -1).length == location.endLine() - location.startLine() + 1
                && source.contains(needle);
    }

    private Replacement replacement(JsonObject item, SourceLocation primary) {
        if (!item.has("replacement") || item.get("replacement").isJsonNull()) {
            return null;
        }
        JsonObject object = item.getAsJsonObject("replacement");
        SourceLocation location = location(object, "location");
        return primary.path().equals(location.path()) && valid(location, true)
                ? new Replacement(location, string(object.get("content"))) : null;
    }

    static boolean overlaps(SourceLocation left, SourceLocation right) {
        return left.path().equals(right.path()) && left.startLine() <= right.endLine()
                && right.startLine() <= left.endLine();
    }

    private static boolean hasPrimaryEvidence(SourceLocation primary, List<Quote> evidence) {
        return evidence.stream().anyMatch(quote -> overlaps(primary, quote.location()));
    }

    private static String key(String value, String fallback) {
        return (value == null ? fallback : value).toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
    }

    private static String normalizeLines(String content) {
        return content.replace("\r\n", "\n").replace('\r', '\n');
    }

    static JsonObject object(String json) {
        if (json == null || json.isBlank()) {
            throw new JsonParseException("Empty result");
        }
        String text = json.strip();
        if (text.startsWith("```json\n") && text.endsWith("```")) {
            text = text.substring(8, text.length() - 3).strip();
        }
        JsonObject object = ReviewPrompts.JSON.fromJson(text, JsonObject.class);
        if (object == null) {
            throw new JsonParseException("Expected an object");
        }
        return object;
    }

    static JsonArray array(JsonObject object, String name, boolean required) {
        var item = object.get(name);
        if (item == null && !required) {
            return new JsonArray();
        }
        if (item == null || !item.isJsonArray()) {
            throw new JsonParseException("Expected an array");
        }
        return item.getAsJsonArray();
    }

    static SourceLocation location(JsonObject object, String name) {
        JsonObject location = object.getAsJsonObject(name);
        if (location == null) {
            throw new JsonParseException("Expected a location");
        }
        return new SourceLocation(required(location, "path"), integer(location.get("startLine")),
                integer(location.get("endLine")));
    }

    static int integer(JsonElement item) {
        if (item == null || !item.isJsonPrimitive() || !item.getAsJsonPrimitive().isNumber()) {
            throw new JsonParseException("Expected an integer");
        }
        return item.getAsBigDecimal().intValueExact();
    }

    static String required(JsonObject object, String name) {
        String value = optional(object, name);
        if (value == null) {
            throw new JsonParseException("Expected text");
        }
        return value;
    }

    static String optional(JsonObject object, String name) {
        JsonElement item = object.get(name);
        if (item == null || item.isJsonNull()) {
            return null;
        }
        String value = string(item);
        return value.isBlank() ? null : value;
    }

    private static String string(JsonElement item) {
        if (item == null || !item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) {
            throw new JsonParseException("Expected text");
        }
        return item.getAsString();
    }
}

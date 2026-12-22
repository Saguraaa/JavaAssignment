package review.api;

import java.time.Instant;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonParseException;
import com.google.gson.JsonSerializer;
import com.google.gson.Strictness;

public final class JsonCodec {
    private JsonCodec() { }

    /** 统一时间和枚举的 JSON 格式，拒绝无法识别的来源和文件角色。 */
    public static Gson gson() {
        return new GsonBuilder()
                .setStrictness(Strictness.STRICT)
                .disableHtmlEscaping()
                // Unknown enum spellings must not enter the default TARGET or API path.
                .registerTypeAdapter(SourceFile.Role.class, exactEnum(SourceFile.Role.class))
                .registerTypeAdapter(ReviewRequest.Origin.class, exactEnum(ReviewRequest.Origin.class))
                .registerTypeAdapter(Instant.class, (JsonSerializer<Instant>)
                        (value, type, context) -> new JsonPrimitive(value.toString()))
                .registerTypeAdapter(Instant.class, (JsonDeserializer<Instant>)
                        (json, type, context) -> Instant.parse(json.getAsString()))
                .create();
    }

    private static <T extends Enum<T>> JsonDeserializer<T> exactEnum(Class<T> type) {
        return (value, ignored, context) -> {
            if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                try {
                    return Enum.valueOf(type, value.getAsString());
                } catch (IllegalArgumentException ex) {
                    throw new JsonParseException("Invalid " + type.getSimpleName());
                }
            }
            throw new JsonParseException("Expected a string for " + type.getSimpleName());
        };
    }
}

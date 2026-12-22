package review.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;

import review.api.JsonCodec;
import review.api.ModelClient.FailureKind;
import review.api.ModelClient.Message;
import review.api.ModelClient.ModelFailure;
import review.api.ModelClient.Request;
import review.api.ModelClient.Response;
import review.api.ModelClient.Role;
import review.api.ModelClient.ToolCall;
import review.api.ModelClient.ToolSpec;
import review.api.ModelClient.Usage;

final class ChatCompletionJson {
    private static final Gson GSON = JsonCodec.gson().newBuilder().serializeNulls().create();

    private ChatCompletionJson() { }

    /** 将对话和可用工具转换为模型接口的请求体，按服务类型设置回复格式。 */
    static String encode(Request request, String model, boolean deepSeek) throws ModelFailure {
        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("max_tokens", request.maxOutputTokens());
        body.addProperty("stream", false);
        if (deepSeek) {
            JsonObject thinking = new JsonObject();
            thinking.addProperty("type", "disabled");
            body.add("thinking", thinking);
            JsonObject format = new JsonObject();
            format.addProperty("type", "json_object");
            body.add("response_format", format);
        }
        JsonArray messages = new JsonArray();
        request.messages().forEach(message -> messages.add(encodeMessage(message)));
        body.add("messages", messages);
        if (!request.tools().isEmpty()) {
            JsonArray tools = new JsonArray();
            for (ToolSpec specification : request.tools()) {
                tools.add(encodeTool(specification));
            }
            body.add("tools", tools);
        }
        return GSON.toJson(body);
    }

    private static JsonObject encodeMessage(Message message) {
        JsonObject json = new JsonObject();
        json.addProperty("role", message.role().name().toLowerCase(Locale.ROOT));
        if (message.content() == null) {
            json.add("content", JsonNull.INSTANCE);
        } else {
            json.addProperty("content", message.content());
        }
        if (message.role() == Role.TOOL) {
            json.addProperty("tool_call_id", message.toolCallId());
        }
        if (!message.toolCalls().isEmpty()) {
            JsonArray calls = new JsonArray();
            for (ToolCall call : message.toolCalls()) {
                JsonObject function = new JsonObject();
                function.addProperty("name", call.name());
                function.addProperty("arguments", call.argumentsJson());
                JsonObject tool = functionTool(function);
                tool.addProperty("id", call.id());
                calls.add(tool);
            }
            json.add("tool_calls", calls);
        }
        return json;
    }

    private static JsonObject encodeTool(ToolSpec specification) throws ModelFailure {
        try {
            JsonObject parameters = object(GSON.fromJson(specification.parametersJson(), JsonElement.class));
            JsonObject function = new JsonObject();
            function.addProperty("name", specification.name());
            function.addProperty("description", specification.description());
            function.add("parameters", parameters);
            return functionTool(function);
        } catch (JsonParseException | IllegalArgumentException exception) {
            throw new ModelFailure(FailureKind.CONFIGURATION, "Invalid model tool schema", false, null);
        }
    }

    private static JsonObject functionTool(JsonObject function) {
        JsonObject tool = new JsonObject();
        tool.addProperty("type", "function");
        tool.add("function", function);
        return tool;
    }

    /** 检查模型的结束状态，提取回复正文、工具调用和用量信息。 */
    static Response decode(String body) throws ModelFailure {
        try {
            JsonObject root = object(GSON.fromJson(body, JsonElement.class));
            if (!missing(root.get("error"))) {
                throw new ModelFailure(FailureKind.RESPONSE, "Model generation interrupted", true, null);
            }
            JsonElement choices = root.get("choices");
            if (missing(choices) || !choices.isJsonArray() || choices.getAsJsonArray().isEmpty()) {
                throw new IllegalArgumentException();
            }
            JsonObject choice = object(choices.getAsJsonArray().get(0));
            checkFinishReason(optionalText(choice.get("finish_reason")));
            JsonObject message = object(choice.get("message"));
            String content = optionalText(message.get("content"));
            List<ToolCall> calls = decodeCalls(message.get("tool_calls"));
            if (calls.isEmpty() && (content == null || content.isBlank())) {
                throw new ModelFailure(FailureKind.RESPONSE, "Empty model completion", true, null);
            }
            return new Response(content, calls, decodeUsage(root.get("usage")));
        } catch (JsonParseException | IllegalArgumentException | ArithmeticException exception) {
            throw new ModelFailure(FailureKind.RESPONSE, "Model returned an invalid completion", false, null);
        }
    }

    private static void checkFinishReason(String reason) throws ModelFailure {
        if ("length".equals(reason)) {
            throw new ModelFailure(FailureKind.RESPONSE, "Model completion reached the output limit", false, null);
        }
        if ("content_filter".equals(reason)) {
            throw new ModelFailure(FailureKind.RESPONSE, "Model completion was filtered", false, null);
        }
        if ("insufficient_system_resource".equals(reason) || "aborted".equals(reason)) {
            throw new ModelFailure(FailureKind.RESPONSE, "Model generation interrupted", true, null);
        }
        if (reason != null && !"stop".equals(reason) && !"tool_calls".equals(reason)) {
            throw new ModelFailure(FailureKind.RESPONSE, "Unknown model finish reason", false, null);
        }
    }

    private static List<ToolCall> decodeCalls(JsonElement value) {
        if (missing(value)) {
            return List.of();
        }
        if (!value.isJsonArray()) {
            throw new IllegalArgumentException();
        }
        List<ToolCall> calls = new ArrayList<>();
        for (JsonElement element : value.getAsJsonArray()) {
            JsonObject call = object(element);
            if (!"function".equals(text(call.get("type")))) {
                throw new IllegalArgumentException();
            }
            JsonObject function = object(call.get("function"));
            calls.add(new ToolCall(text(call.get("id")), text(function.get("name")), text(function.get("arguments"))));
        }
        return calls;
    }

    private static Usage decodeUsage(JsonElement value) {
        if (missing(value)) {
            return null;
        }
        JsonObject usage = object(value);
        return new Usage(tokens(usage.get("prompt_tokens")), tokens(usage.get("completion_tokens")));
    }

    private static long tokens(JsonElement value) {
        if (missing(value) || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException();
        }
        return value.getAsBigDecimal().longValueExact();
    }

    private static String optionalText(JsonElement value) {
        return missing(value) ? null : text(value);
    }

    private static String text(JsonElement value) {
        if (missing(value) || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new IllegalArgumentException();
        }
        return value.getAsString();
    }

    private static JsonObject object(JsonElement value) {
        if (value == null || !value.isJsonObject()) {
            throw new IllegalArgumentException();
        }
        return value.getAsJsonObject();
    }

    private static boolean missing(JsonElement value) {
        return value == null || value.isJsonNull();
    }
}

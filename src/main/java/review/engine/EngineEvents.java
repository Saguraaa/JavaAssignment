package review.engine;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import review.api.EventSink;
import review.api.ExecutionEvent;
import review.api.ExecutionEvent.Stage;
import review.api.ExecutionEvent.State;
import review.api.ModelClient.Usage;
import review.api.ReviewReport.Agent;
import review.api.SourceTools.Name;

final class EngineEvents {
    /** 用节点编号关联同一步骤的开始和结束事件，父节点编号标明它属于哪个上级步骤。 */
    record Node(String id, String parent, Stage stage, String batch, Agent agent, Name tool) { }

    private final UUID task;
    private final EventSink sink;
    // 尚未结束的审查步骤，便于任务中断时补发结束事件。
    private final Map<String, Node> open = new LinkedHashMap<>();
    private int next;
    private boolean sealed;

    EngineEvents(UUID task, EventSink sink) {
        this.task = task;
        this.sink = sink;
    }

    /** 记录审查步骤的父子关系，发出开始事件。 */
    synchronized Node start(Node parent, Stage stage, String batch, Agent agent, Name tool,
                            String summary, String parameters) {
        Node node = new Node("engine-" + ++next, parent == null ? "task" : parent.id(), stage, batch, agent, tool);
        if (!sealed) {
            open.put(node.id(), node);
            emit(node, State.STARTED, summary, parameters, null, null);
        }
        return node;
    }

    synchronized void finish(Node node, State state, String summary, String result, Usage usage) {
        if (open.remove(node.id()) != null) {
            emit(node, state, summary, null, result, usage);
        }
    }

    synchronized void skip(Node parent, Stage stage, String batch, Agent agent, String summary) {
        if (!sealed) {
            emit(new Node("engine-" + ++next, parent == null ? "task" : parent.id(), stage, batch, agent, null),
                    State.SKIPPED, summary, null, null, null);
        }
    }

    /** 结束仍在进行的步骤，停止接收该任务的后续事件。 */
    synchronized void seal(boolean cancelled) {
        List<Node> pending = new ArrayList<>(open.values());
        for (Node node : pending.reversed()) {
            finish(node, cancelled ? State.CANCELLED : State.FAILED,
                    cancelled ? "Review cancelled." : "Review ended before this operation completed.", null, null);
        }
        sealed = true;
    }

    private void emit(Node node, State state, String summary, String parameters, String result, Usage usage) {
        sink.emit(new ExecutionEvent(task, 0, Instant.now(), node.id(), node.parent(), node.stage(), state,
                node.batch(), node.agent(), node.tool(), summary, parameters, result, usage, null));
    }
}

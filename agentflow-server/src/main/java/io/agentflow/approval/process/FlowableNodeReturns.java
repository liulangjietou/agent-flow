package io.agentflow.approval.process;

import io.agentflow.common.JsonUtil;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import org.flowable.engine.RuntimeService;
import org.flowable.task.api.history.HistoricTaskInstance;
import org.springframework.stereotype.Component;

/**
 * 记录本实例内退回到前序节点的时刻；节点因此可能在一轮内激活多次，读取“本次激活”的意见必须以此为界。
 * @author owlzhangfq@gmail.com
 */
@Component
public class FlowableNodeReturns {
    static final String VARIABLE = "agentflowNodeReturns";
    private final RuntimeService runtime;
    private final JsonUtil json;

    /** 与引擎实例同事务保存，不另建状态表。 */
    public FlowableNodeReturns(RuntimeService runtime, JsonUtil json) { this.runtime = runtime; this.json = json; }

    /** 从未退回的实例返回空列表。 */
    public List<Entry> read(String processInstanceId) {
        return runtime.getVariableLocal(processInstanceId, VARIABLE) instanceof String stored ? json.read(stored, History.class).entries() : List.of();
    }

    /** 在移动执行位置之前登记，新待办的创建时间不早于该时刻。 */
    public void record(String processInstanceId, String nodeId, Instant at) {
        var entries = new ArrayList<>(read(processInstanceId));
        entries.add(new Entry(nodeId, at));
        runtime.setVariableLocal(processInstanceId, VARIABLE, json.write(new History(entries)));
    }

    /** 退回只在没有其他并行待办时发生，因此当前会签节点的意见都晚于最近一次退回。 */
    public List<HistoricTaskInstance> sinceLatest(String processInstanceId, List<HistoricTaskInstance> tasks) {
        var entries = read(processInstanceId);
        if (entries.isEmpty()) return tasks;
        Date latest = Date.from(entries.get(entries.size() - 1).at());
        return tasks.stream().filter(task -> !task.getCreateTime().before(latest)).toList();
    }

    /**
     * 一次退回的目标节点与时刻。
     * @author owlzhangfq@gmail.com
     */
    public record Entry(String nodeId, Instant at) { }

    /**
     * 按发生顺序追加，不改写已有记录。
     * @author owlzhangfq@gmail.com
     */
    public record History(List<Entry> entries) {
        /** 反序列化后保持不可变。 */
        public History { entries = List.copyOf(entries); }
    }
}

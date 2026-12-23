package io.agentflow.agent.insights;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentflow.agent.AgentPricebook;
import io.agentflow.common.ErrorCode;
import io.agentflow.common.JsonUtil;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 读取管理员维护的价格文件；每次查询重新读取，换价不需要重启，文件有误时停止估算而不是沿用旧价。
 * @author owlzhangfq@gmail.com
 */
@Component
public class AgentPricebookSource {
    private static final Logger LOG = LoggerFactory.getLogger(AgentPricebookSource.class);
    private static final long MAX_BYTES = 1_048_576;
    private final JsonUtil json;
    private final String file;

    /** 路径只来自部署配置，HTTP 请求不能指定文件。 */
    public AgentPricebookSource(JsonUtil json, @Value("${agentflow.agent-insights.pricebook-file:}") String file) { this.json = json; this.file = file; }

    /** 返回当前价格及其状态；未配置和内容有误都不产生估算金额。 */
    public Loaded load() {
        if (StringUtils.isBlank(file)) return new Loaded(Status.NOT_CONFIGURED, new AgentPricebook(List.of()));
        try {
            var path = Path.of(file);
            if (Files.size(path) > MAX_BYTES) throw new IOException("Agent price file is too large");
            var prices = new ArrayList<AgentPricebook.Price>();
            var root = json.read(Files.readString(path), JsonNode.class).path("prices");
            if (!root.isArray() || root.isEmpty()) throw new IllegalArgumentException("Agent price file has no prices");
            for (var item : root) prices.add(new AgentPricebook.Price(text(item, "provider"), text(item, "model"), text(item, "version"), text(item, "currency"),
                    OffsetDateTime.parse(text(item, "valid_from")).toInstant(), OffsetDateTime.parse(text(item, "valid_until")).toInstant(),
                    rate(item, "input_per_million"), rate(item, "output_per_million"), item.hasNonNull("reasoning_per_million") ? rate(item, "reasoning_per_million") : null));
            return new Loaded(Status.AVAILABLE, new AgentPricebook(prices));
        } catch (IOException | RuntimeException failure) {
            LOG.error("Agent price file is unreadable, errorCode={}, exceptionType={}", ErrorCode.INVALID_AGENT_PRICEBOOK.name(), failure.getClass().getSimpleName());
            return new Loaded(Status.INVALID, new AgentPricebook(List.of()));
        }
    }

    private static String text(JsonNode item, String field) {
        if (!item.path(field).isTextual()) throw new IllegalArgumentException("Agent price field must be text");
        return item.path(field).textValue();
    }
    private static BigDecimal rate(JsonNode item, String field) { return new BigDecimal(text(item, field)); }

    /**
     * 价格依据是否可用。
     * @author owlzhangfq@gmail.com
     */
    public enum Status { NOT_CONFIGURED, AVAILABLE, INVALID }

    /**
     * 一次查询使用的价格快照。
     * @author owlzhangfq@gmail.com
     */
    public record Loaded(Status status, AgentPricebook prices) { }
}

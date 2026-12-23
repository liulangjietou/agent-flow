package io.agentflow.agent;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 双回环目标夹具：全局配置指向只计数的服务 A，被测用途仍指向原有模型服务 B；关闭时恢复原配置。
 * @author owlzhangfq@gmail.com
 */
public final class SeparateModelTargets implements AutoCloseable {
    public static final String PURPOSE_PROVIDER = "purpose-model";
    public static final int PURPOSE_TIMEOUT_SECONDS = 120;
    private static final int GLOBAL_TIMEOUT_SECONDS = 1;
    private final AtomicInteger globalRequests = new AtomicInteger();
    private final HttpServer global;
    private final AssistConfiguration configuration;
    private final String endpoint;
    private final String provider;
    private final int timeout;
    private final Map<String, AssistConfiguration.Purpose> purposes;

    /** 只为指定用途保留原模型地址，其余用途落到服务 A。 */
    public SeparateModelTargets(AssistConfiguration configuration, String promptVersion) throws IOException {
        this.configuration = configuration;
        endpoint = configuration.getEndpoint(); provider = configuration.getProviderId();
        timeout = configuration.getTimeoutSeconds(); purposes = configuration.getPurposes();
        global = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        global.createContext("/", exchange -> { globalRequests.incrementAndGet(); exchange.sendResponseHeaders(503, -1); exchange.close(); });
        global.start();
        var purpose = new AssistConfiguration.Purpose();
        purpose.setEndpoint(endpoint); purpose.setProviderId(PURPOSE_PROVIDER); purpose.setTimeoutSeconds(PURPOSE_TIMEOUT_SECONDS);
        configuration.setEndpoint(globalEndpoint()); configuration.setProviderId("global-model");
        configuration.setTimeoutSeconds(GLOBAL_TIMEOUT_SECONDS);
        configuration.setPurposes(Map.of(AssistConfiguration.purposeKey(promptVersion), purpose));
    }

    /** 服务 A 的完整端点，用于模拟确认后改发。 */
    public String globalEndpoint() { return "http://127.0.0.1:" + global.getAddress().getPort() + "/v1/chat/completions"; }
    /** 用途实际目标 B 的主机与端口。 */
    public String purposeDestination() { return URI.create(endpoint).getAuthority(); }
    /** 服务 A 收到的请求数，任何场景都应为零。 */
    public int globalRequests() { return globalRequests.get(); }

    @Override public void close() {
        global.stop(0);
        configuration.setEndpoint(endpoint); configuration.setProviderId(provider);
        configuration.setTimeoutSeconds(timeout); configuration.setPurposes(purposes);
    }
}

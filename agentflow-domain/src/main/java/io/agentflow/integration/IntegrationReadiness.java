package io.agentflow.integration;

import java.time.Instant;

/**
 * 企业接入能力的状态判断：保存配置、正在使用和真实跑通是三件不同的事，不能互相推断。
 * @author owlzhangfq@gmail.com
 */
public final class IntegrationReadiness {
    private IntegrationReadiness() { }

    /**
     * RUNNING 表示正在使用但还没有真实结果；VERIFIED 和 FAILED 只来自最近一次真实结果。
     * @author owlzhangfq@gmail.com
     */
    public enum State { NOT_CONFIGURED, SAVED, RUNNING, VERIFIED, FAILED }

    /** 停用后以前的成功不再代表现在可用；最近一次失败晚于成功时按失败处理。 */
    public static State of(boolean configured, boolean running, Instant succeededAt, Instant failedAt) {
        if (!configured) return State.NOT_CONFIGURED;
        if (!running) return State.SAVED;
        if (failedAt != null && (succeededAt == null || failedAt.isAfter(succeededAt))) return State.FAILED;
        return succeededAt == null ? State.RUNNING : State.VERIFIED;
    }
}

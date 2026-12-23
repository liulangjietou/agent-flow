-- 租户级运行统计与每日配额按记录时间读取，不必扫描其他租户。
CREATE INDEX idx_agent_usage_tenant ON agent_execution_usage(tenant_id,recorded_at,run_id,kind);

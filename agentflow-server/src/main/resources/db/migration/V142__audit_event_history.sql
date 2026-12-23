-- 归档只改变审计事件的存放位置；历史事实类查询统一读取本视图，已经在归档表中的存量事件随升级恢复可见。
-- 归档在同一事务内先写归档表再删热表，单条查询不会重复或遗漏同一事件。
CREATE VIEW audit_event_history AS
SELECT id, tenant_id, event_id, aggregate_type, aggregate_id, aggregate_version,
       application_id, action, actor_id, payload_json, occurred_at
FROM audit_event
UNION ALL
SELECT id, tenant_id, event_id, aggregate_type, aggregate_id, aggregate_version,
       application_id, action, actor_id, payload_json, occurred_at
FROM audit_event_archive;

-- 与热表相同的读取索引；新的时间索引覆盖原索引，并支持同时间事件的稳定分页。
CREATE INDEX idx_audit_archive_time ON audit_event_archive (tenant_id, occurred_at DESC, id DESC);
CREATE INDEX idx_audit_archive_actor_time ON audit_event_archive (tenant_id, actor_id, occurred_at DESC, id DESC);
CREATE INDEX idx_audit_archive_application_time ON audit_event_archive (tenant_id, application_id, occurred_at, id);
CREATE INDEX idx_audit_archive_aggregate ON audit_event_archive (tenant_id, aggregate_type, aggregate_id, occurred_at);
DROP INDEX idx_audit_archive_tenant_time;

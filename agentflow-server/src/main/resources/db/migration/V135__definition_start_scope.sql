-- 按流程标识限制可发起人员；没有记录的流程保持全员可发起，不改变已有流程的行为。
CREATE TABLE definition_start_scope (
    tenant_id VARCHAR(64) NOT NULL,
    process_key VARCHAR(128) NOT NULL,
    revision BIGINT NOT NULL,
    rules_json TEXT NOT NULL,
    changed_by VARCHAR(128) NOT NULL,
    authorized_role VARCHAR(32) NOT NULL,
    changed_at TIMESTAMP WITH TIME ZONE NOT NULL,
    reason VARCHAR(2000) NOT NULL,
    PRIMARY KEY (tenant_id, process_key, revision),
    CONSTRAINT ck_start_scope_revision CHECK (revision > 0),
    CONSTRAINT ck_start_scope_role CHECK (authorized_role IN ('ADMIN', 'PROCESS_ADMIN'))
);

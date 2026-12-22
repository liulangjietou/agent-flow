-- 审批节点对申请内容的修改单独留痕；提交轮次快照保持申请人提交时的原文，不为历史记录补造数据。
CREATE TABLE task_field_change (
    id VARCHAR(36) PRIMARY KEY,
    tenant_id VARCHAR(64) NOT NULL,
    application_id VARCHAR(36) NOT NULL,
    round_no INTEGER NOT NULL,
    application_version BIGINT NOT NULL,
    task_id VARCHAR(64) NOT NULL,
    node_id VARCHAR(128) NOT NULL,
    node_name VARCHAR(255),
    actor_id VARCHAR(128) NOT NULL,
    before_json TEXT NOT NULL,
    after_json TEXT NOT NULL,
    changed_at TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_task_field_change_application FOREIGN KEY (application_id) REFERENCES approval_application(id),
    CONSTRAINT uk_task_field_change_version UNIQUE (application_id, application_version),
    CONSTRAINT ck_task_field_change_round CHECK (round_no > 0),
    CONSTRAINT ck_task_field_change_version CHECK (application_version > 0)
);

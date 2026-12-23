-- 代理催办按提醒时间区分多次来源，旧来源和主键保持不变。
ALTER TABLE approval_proxy_notification DROP CONSTRAINT ck_proxy_notification_kind_v98;
ALTER TABLE approval_proxy_notification ADD CONSTRAINT ck_proxy_notification_kind_v141 CHECK (
    (event_version=0 AND kind IN ('TASK_PENDING','TASK_OVERDUE')) OR
    (event_version>0 AND kind IN ('APPLICATION_WITHDRAWN','APPLICATION_CANCELLED','APPLICATION_RETURNED',
        'APPLICATION_REJECTED','APPLICATION_PAUSED','APPLICATION_RESUMED','TASK_COUNTERSIGN_REMOVED','TASK_COUNTERSIGN_COMPLETED','TASK_URGED'))
);

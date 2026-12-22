-- 存量授权继续只覆盖原发布版本；PROCESS 以所选版本的流程标识覆盖全部发布版本，包含以后发布的版本。
ALTER TABLE organization_approval_proxy ADD COLUMN scope VARCHAR(16) DEFAULT 'VERSION' NOT NULL;
ALTER TABLE organization_approval_proxy ADD CONSTRAINT ck_approval_proxy_scope CHECK (scope IN ('VERSION','PROCESS'));

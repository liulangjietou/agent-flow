package io.agentflow.attachment;


import io.agentflow.common.ErrorCode;
import io.agentflow.attachment.mapper.AttachmentRepositoryMapper;
import io.agentflow.common.DomainException;
import io.agentflow.mybatis.SqlRow;
import io.agentflow.mybatis.SqlRows;

import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/**
 * 文件元数据与轮次引用仓储，所有读写同时绑定租户和申请。
 *
 * @author owlzhangfq@gmail.com
 */
@Repository
public class JdbcAttachmentRepository {
    private final AttachmentRepositoryMapper sqlMapper;

    /** 注入本用例共享的持久化依赖。 */
    public JdbcAttachmentRepository(AttachmentRepositoryMapper sqlMapper) {
        this.sqlMapper = sqlMapper;
    }

    /** 与申请状态写入共用行锁，避免上传完成和提交在不同状态下交叉通过。 */
    public void lockApplication(String tenant, UUID application) {
        if (SqlRows.maps(sqlMapper.lockApplication(tenant, application.toString())).isEmpty()) {
            throw new DomainException(ErrorCode.NOT_FOUND, "Application not found");
        }
    }

    /** 限额统计包含未完成和已移除引用的上传，防止通过失败重试绕过持久存储上限。 */
    public void requireCapacity(
            String tenant, UUID application, long size, long maxBytes, int maxUploads) {
        var totals = SqlRows.single(sqlMapper.requireCapacity(tenant, application.toString()));
        if (((Number) totals.get("uploads")).longValue() >= maxUploads
                || ((Number) totals.get("bytes")).longValue() > maxBytes - size) {
            throw new DomainException(ErrorCode.ATTACHMENT_QUOTA_EXCEEDED, "Application attachment storage limit reached");
        }
    }

    /** 登记固定内容身份，上传不能更换所属字段或摘要。 */
    public void insert(Attachment file) {
        sqlMapper.insert(
                file.id().toString(),
                file.tenantId(),
                file.applicationId().toString(),
                file.fieldPath(),
                file.filename(),
                file.size(),
                file.sha256(),
                file.createdBy(),
                OffsetDateTime.ofInstant(file.createdAt(), ZoneOffset.UTC),
                file.status().name(),
                file.contentId().equals(file.id()) ? null : file.contentId().toString());
    }

    /** 先由调用方验证申请访问权限，再读取该申请内的附件。 */
    public Attachment get(String tenant, UUID application, UUID id) {
        return SqlRows.map(sqlMapper.get(tenant, application.toString(), id.toString()), JdbcAttachmentRepository::map)
                .stream()
                .findFirst()
                .orElseThrow(() -> new DomainException(ErrorCode.NOT_FOUND, "Attachment not found"));
    }

    /** 返回申请登记的全部附件，包含尚未上传完成的登记。 */
    public List<Attachment> findAll(String tenant, UUID application) {
        return SqlRows.map(sqlMapper.findAll(tenant, application.toString()), JdbcAttachmentRepository::map);
    }

    /** 只用于删除从未提交的草稿；已被轮次冻结的附件由外键阻止删除。 */
    public void deleteAll(String tenant, UUID application) {
        sqlMapper.deleteAll(tenant, application.toString());
    }

    private static Attachment map(SqlRow row) {
        return new Attachment(
                UUID.fromString(row.getString("id")),
                row.getString("tenant_id"),
                UUID.fromString(row.getString("application_id")),
                row.getString("field_path"),
                row.getString("filename"),
                row.getLong("byte_size"),
                row.getString("sha256"),
                row.getString("created_by"),
                row.getObject("created_at", OffsetDateTime.class).toInstant(),
                Attachment.Status.valueOf(row.getString("status")),
                row.getString("content_id") == null ? null : UUID.fromString(row.getString("content_id")));
    }

    /** 完成后不可降级；并发失败不能覆盖另一次成功上传。 */
    public void transition(Attachment file, Attachment.Status status) {
        sqlMapper.transition(
                status.name(),
                file.tenantId(),
                file.applicationId().toString(),
                file.id().toString());
    }

    /** 与申请提交处于同一事务，只追加真实轮次引用。 */
    public void freeze(Attachment file, int round) {
        sqlMapper.freeze(
                file.tenantId(),
                file.applicationId().toString(),
                round,
                file.fieldPath(),
                file.id().toString());
    }

    /** 历史下载必须有当轮引用，不能仅凭当前字段和猜测的文件标识获得内容。 */
    public boolean frozen(Attachment file, int round) {
        return SqlRows.single(
                        sqlMapper.frozen(
                                file.tenantId(),
                                file.applicationId().toString(),
                                round,
                                file.fieldPath(),
                                file.id().toString()))
                == 1;
    }
}

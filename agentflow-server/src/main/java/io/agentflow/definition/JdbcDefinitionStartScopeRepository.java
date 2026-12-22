package io.agentflow.definition;

import io.agentflow.common.DomainException;
import io.agentflow.common.ErrorCode;
import io.agentflow.common.JsonUtil;
import io.agentflow.definition.mapper.DefinitionStartScopeRepositoryMapper;
import io.agentflow.mybatis.SqlRow;
import io.agentflow.mybatis.SqlRows;
import java.sql.Timestamp;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Repository;

/**
 * 发起范围仓储，主键保证同一修订只能提交一次。
 * @author owlzhangfq@gmail.com
 */
@Repository
public class JdbcDefinitionStartScopeRepository implements DefinitionStartScopeRepository {
    private final DefinitionStartScopeRepositoryMapper sqlMapper;
    private final JsonUtil json;

    /** 使用业务数据源，参与外层用例事务。 */
    public JdbcDefinitionStartScopeRepository(DefinitionStartScopeRepositoryMapper sqlMapper, JsonUtil json) {
        this.sqlMapper = sqlMapper;
        this.json = json;
    }

    @Override
    public void append(DefinitionStartScope scope) {
        try {
            sqlMapper.append(scope.tenantId(), scope.processKey(), scope.revision(), json.write(scope.rules()), scope.changedBy(),
                    scope.authorizedRole(), Timestamp.from(scope.changedAt()), scope.reason());
        } catch (DuplicateKeyException conflict) {
            throw new DomainException(ErrorCode.CONCURRENCY_CONFLICT, "Start scope has changed", conflict);
        }
    }

    @Override
    public Optional<DefinitionStartScope> current(String tenantId, String processKey) {
        return history(tenantId, processKey, 1).stream().findFirst();
    }

    @Override
    public List<DefinitionStartScope> current(String tenantId) { return SqlRows.map(sqlMapper.currentAll(tenantId), this::map); }

    @Override
    public List<DefinitionStartScope> history(String tenantId, String processKey, int limit) {
        return SqlRows.map(sqlMapper.history(tenantId, processKey, limit), this::map);
    }

    private DefinitionStartScope map(SqlRow row) {
        return new DefinitionStartScope(row.getString("tenant_id"), row.getString("process_key"), row.getLong("revision"),
                List.of(json.read(row.getString("rules_json"), String[].class)), row.getString("changed_by"), row.getString("authorized_role"),
                row.getTimestamp("changed_at").toInstant(), row.getString("reason"));
    }
}

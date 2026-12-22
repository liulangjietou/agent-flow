package io.agentflow.approval.process;

import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import org.flowable.common.engine.api.FlowableOptimisticLockingException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionTimedOutException;

/**
 * 判断失败是否由数据库锁竞争、连接中断等短暂原因引起；业务规则和程序错误重试也不会成功，不在此列。
 * @author owlzhangfq@gmail.com
 */
final class TransientFailures {
    private static final int MAX_CAUSE_DEPTH = 20;
    private static final String CONNECTION_FAILURE = "08";
    private static final String TRANSACTION_ROLLBACK = "40";
    private static final String LOCK_NOT_AVAILABLE = "55P03";
    private static final String QUERY_CANCELED = "57014";

    private TransientFailures() { }

    /** 引擎会把数据库异常包装为自己的类型，因此沿原因链逐层判断。 */
    static boolean matches(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++, current = current.getCause()) {
            if (current instanceof TransientDataAccessException || current instanceof RecoverableDataAccessException
                    || current instanceof DataAccessResourceFailureException || current instanceof CannotCreateTransactionException
                    || current instanceof TransactionTimedOutException || current instanceof FlowableOptimisticLockingException
                    || current instanceof SQLTransientException || current instanceof SQLRecoverableException) return true;
            if (current instanceof SQLException sql && transientState(sql.getSQLState())) return true;
        }
        return false;
    }

    private static boolean transientState(String state) {
        return state != null && (state.startsWith(CONNECTION_FAILURE) || state.startsWith(TRANSACTION_ROLLBACK)
                || LOCK_NOT_AVAILABLE.equals(state) || QUERY_CANCELED.equals(state));
    }
}

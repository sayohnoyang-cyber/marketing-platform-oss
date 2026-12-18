package com.sayohno.marketing.common.tx;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 统一事务后置钩子：
 * 存在活跃事务时延迟至提交/回滚后执行，避免事务未提交前删缓存被并发读回填脏数据，
 * 或在回滚时自动补偿 Redis 预扣；无活跃事务时 afterCommit 立即执行。
 */
public final class TransactionHooks {
    private static final ThreadLocal<Boolean> IN_AFTER_COMMIT = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private TransactionHooks() {
    }

    public static void afterCommit(Runnable action) {
        if (action == null) {
            return;
        }
        if (Boolean.TRUE.equals(IN_AFTER_COMMIT.get())
                || !TransactionSynchronizationManager.isSynchronizationActive()
                || !TransactionSynchronizationManager.isActualTransactionActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                Boolean previous = IN_AFTER_COMMIT.get();
                IN_AFTER_COMMIT.set(Boolean.TRUE);
                try {
                    action.run();
                } finally {
                    if (Boolean.TRUE.equals(previous)) {
                        IN_AFTER_COMMIT.set(Boolean.TRUE);
                    } else {
                        IN_AFTER_COMMIT.remove();
                    }
                }
            }
        });
    }

    public static void afterRollback(Runnable action) {
        if (action == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status != STATUS_COMMITTED) {
                        action.run();
                    }
                }
            });
        }
    }
}

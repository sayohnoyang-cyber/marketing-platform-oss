package com.sayohno.marketing.coupon.service;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 事务提交后动作调度器。
 * 在活跃数据库事务中注册 afterCommit 回调，防止事务回滚引发 Redis 等外部状态漂移；
 * 非事务场景下直接同步执行，兼顾非事务调用与单测场景。
 */
final class TransactionAfterCommit {
    private TransactionAfterCommit() {
    }

    static void run(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
            return;
        }
        action.run();
    }
}

package com.abhi.dsaledger.config;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;

import javax.sql.DataSource;

import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs a small JDBC write whose failure must not fail the caller (an audit record, a security alert).
 *
 * <p>Inside the caller's transaction it uses a savepoint on that transaction's own connection, so a failed write
 * rolls back only itself (PostgreSQL would otherwise abort the whole transaction). It never asks the pool for a
 * second connection while holding one: with every connection held by a caller waiting for its second, nothing
 * could proceed. Outside a transaction the write gets a transaction of its own.
 */
@Component
public class IsolatedWrites {

    private final DataSource dataSource;
    private final TransactionTemplate own;

    public IsolatedWrites(DataSource dataSource, PlatformTransactionManager txManager) {
        this.dataSource = dataSource;
        this.own = new TransactionTemplate(txManager);
    }

    public void run(Runnable work) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            own.executeWithoutResult(s -> work.run());
            return;
        }
        Connection con = DataSourceUtils.getConnection(dataSource);
        try {
            Savepoint savepoint = con.setSavepoint();
            try {
                work.run();
                con.releaseSavepoint(savepoint);
            } catch (RuntimeException e) {
                con.rollback(savepoint);
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("savepoint failed: " + e.getMessage(), e);
        } finally {
            DataSourceUtils.releaseConnection(con, dataSource);
        }
    }
}

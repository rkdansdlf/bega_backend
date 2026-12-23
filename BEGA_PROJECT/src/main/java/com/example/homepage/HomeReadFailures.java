package com.example.homepage;

import com.example.kbo.validation.ManualBaseballDataRequiredException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.transaction.CannotCreateTransactionException;

import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;

final class HomeReadFailures {

    private HomeReadFailures() {
    }

    static void rethrowRequiredDataOrDatabaseFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ManualBaseballDataRequiredException manualDataRequired) {
                throw manualDataRequired;
            }
            if (cause instanceof DataAccessException dataAccessException) {
                throw dataAccessException;
            }
            if (cause instanceof CannotCreateTransactionException transactionException) {
                throw transactionException;
            }
            if (cause instanceof SQLTransientException || cause instanceof SQLRecoverableException) {
                throw new TransientDataAccessResourceException("Home database read temporarily unavailable", cause);
            }
            if (cause instanceof SQLException) {
                throw new IllegalStateException("Home database read failed", cause);
            }
        }
    }
}

package com.abhi.dsaledger.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLTransientConnectionException;

import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;

class ApiExceptionHandlerTest {

    private final ApiExceptionHandler handler = new ApiExceptionHandler();

    @Test
    void aSaturatedOrSlowDatabaseIsA503WithRetryAfter() {
        for (Exception e : new Exception[] {
            new CannotCreateTransactionException("pool empty", new SQLTransientConnectionException("timeout")),
            new CannotGetJdbcConnectionException("pool empty"),
            new QueryTimeoutException("canceling statement due to statement timeout")}) {
            ResponseEntity<ProblemDetail> r = handler.handleDatabaseBusy(e);
            assertThat(r.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(r.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("5");
            assertThat(r.getBody().getDetail()).isEqualTo("the database is busy; try again shortly");
        }
    }
}

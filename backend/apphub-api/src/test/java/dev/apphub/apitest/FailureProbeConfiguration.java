package dev.apphub.apitest;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Deliberately outside dev.apphub.api/core: only explicit test imports can enable these routes. */
@TestConfiguration(proxyBeanMethods = false)
@Import(FailureProbeConfiguration.FailureProbe.class)
public class FailureProbeConfiguration {
    @RestController
    static class FailureProbe {
        @GetMapping("/api/v1/test/failure")
        String fail() {
            throw new IllegalStateException("SELECT password_hash FROM app_users; request-secret-must-not-escape");
        }

        @GetMapping("/api/v1/test/data-access-failure")
        String dataAccessFailure() {
            throw new DataAccessResourceFailureException("SELECT password_hash FROM app_users; request-secret-must-not-escape");
        }

        @GetMapping("/api/v1/test/transaction-failure")
        String transactionFailure() {
            throw new CannotCreateTransactionException("SELECT password_hash FROM app_users; request-secret-must-not-escape");
        }
    }
}

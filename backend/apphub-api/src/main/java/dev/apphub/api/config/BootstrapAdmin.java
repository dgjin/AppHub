package dev.apphub.api.config;

import dev.apphub.api.security.PasswordPolicy;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.identity.AppUser;
import dev.apphub.core.identity.UserRepository;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class BootstrapAdmin implements ApplicationRunner {
    private final UserRepository users;
    private final PasswordEncoder passwords;
    private final AuditService audit;
    private final Environment environment;
    private final DataSource dataSource;
    private final TransactionTemplate transactions;

    public BootstrapAdmin(UserRepository users, PasswordEncoder passwords, AuditService audit,
                          Environment environment, DataSource dataSource, PlatformTransactionManager manager) {
        this.users = users;
        this.passwords = passwords;
        this.audit = audit;
        this.environment = environment;
        this.dataSource = dataSource;
        this.transactions = new TransactionTemplate(manager);
    }

    @Override
    public void run(ApplicationArguments args) {
        initialize(environment.getProperty("apphub.bootstrap.admin-username", "admin"),
                environment.getProperty("apphub.bootstrap.admin-password", ""));
    }

    public void initialize(String username, String password) {
        // Keep the MySQL advisory lock until the creation transaction has committed, including
        // when two API instances start against an empty database simultaneously.
        try (Connection connection = dataSource.getConnection()) {
            try (var statement = connection.prepareStatement("SELECT GET_LOCK('apphub.bootstrap.admin', 30)")) {
                try (var result = statement.executeQuery()) {
                    if (!result.next() || result.getInt(1) != 1) {
                        throw new IllegalStateException("Could not acquire administrator bootstrap lock.");
                    }
                }
            }
            try {
                transactions.executeWithoutResult(status -> {
                    if (users.count() != 0) {
                        return;
                    }
                    if (!PasswordPolicy.isValid(password)) {
                        throw new IllegalStateException("APPHUB_BOOTSTRAP_ADMIN_PASSWORD is required on an empty database and must contain 16 to 72 UTF-8 bytes.");
                    }
                    if (username == null || !username.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) {
                        throw new IllegalStateException("Invalid bootstrap administrator username.");
                    }
                    AppUser admin = users.saveAndFlush(new AppUser(username, passwords.encode(password), username, "ADMIN"));
                    audit.record(admin.getId(), null, "USER_BOOTSTRAP", "USER", admin.getId().toString(),
                            "SUCCESS", "Initial administrator created.", UUID.randomUUID().toString());
                });
            } finally {
                try (var statement = connection.prepareStatement("SELECT RELEASE_LOCK('apphub.bootstrap.admin')")) {
                    statement.execute();
                }
            }
        } catch (SQLException error) {
            // The startup exception must not include JDBC URLs, credentials or driver details.
            throw new IllegalStateException("Administrator bootstrap database operation failed.");
        }
    }
}

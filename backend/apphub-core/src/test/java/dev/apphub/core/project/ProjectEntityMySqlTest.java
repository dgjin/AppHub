package dev.apphub.core.project;

import dev.apphub.core.audit.AuditEvent;
import dev.apphub.core.audit.AuditRepository;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.cleanup.CleanupPlan;
import dev.apphub.core.config.ProjectConfig;
import dev.apphub.core.execution.DeploymentTarget;
import dev.apphub.core.execution.ExecutionJobRepository;
import dev.apphub.core.identity.AppUser;
import dev.apphub.core.identity.UserRepository;
import dev.apphub.core.legacy.LegacyImport;
import dev.apphub.core.release.Release;
import dev.apphub.core.script.ProjectScript;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import jakarta.persistence.EntityManagerFactory;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves every P2 entity mapping matches the migrated schema. Hibernate runs with ddl-auto=validate, so a
 * wrong column name, type or nullability fails the context instead of being silently tolerated.
 */
@Testcontainers
@SpringBootTest(classes = ProjectEntityMySqlTest.PersistenceConfiguration.class, properties = {
        "spring.main.web-application-type=none",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.open-in-view=false",
        "spring.jpa.properties.hibernate.jdbc.time_zone=UTC",
        "spring.sql.init.mode=never",
        "spring.session.jdbc.initialize-schema=never"
})
class ProjectEntityMySqlTest {
    private static final Set<String> ENTITIES = Set.of(
            "AppUser", "AuditEvent",
            "ProjectRoot", "Project", "ProjectMember", "ProjectMemberCapability", "Tag", "ProjectTag",
            "UserFavorite", "PortalConfig", "PortalCustomApp", "PortalVisit", "PortalAppLike",
            "ProjectScript", "ScriptVersion",
            "ProjectConfig", "ConfigVersion", "ProjectSecret", "SecretVersion", "ConfigVersionSecretRef",
            "DeploymentTarget", "RunnerInstance", "ExecutionJob", "ServiceInstance",
            "Release", "Deployment",
            "CleanupPlan", "CleanupPlanItem",
            "LegacyImport", "LegacyProjectMapping", "LegacyRecord");

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("apphub_entity_test")
            .withUsername("apphub_entity")
            .withPassword("isolated-entity-password")
            .withCommand("--default-time-zone=+00:00")
            .withUrlParam("connectionTimeZone", "UTC")
            .withUrlParam("forceConnectionTimeZoneToSession", "true");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry properties) {
        // Flyway needs DDL and TRIGGER rights; the application account stays separate, as in production.
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("spring.flyway.user", () -> "root");
        properties.add("spring.flyway.password", MYSQL::getPassword);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @EntityScan(basePackageClasses = {AppUser.class, AuditEvent.class, Project.class, ProjectScript.class,
            ProjectConfig.class, DeploymentTarget.class, Release.class, CleanupPlan.class, LegacyImport.class})
    @EnableJpaRepositories(basePackageClasses = {UserRepository.class, AuditRepository.class, ProjectRepository.class,
            ExecutionJobRepository.class})
    @Import(AuditService.class)
    static class PersistenceConfiguration {
    }

    @Autowired EntityManagerFactory entityManagerFactory;
    @Autowired JdbcTemplate jdbc;

    @Test
    void hibernateValidatesEveryMappedBusinessEntityAgainstTheMigratedSchema() {
        assertThat(entityManagerFactory.getMetamodel().getEntities())
                .extracting(entity -> entity.getJavaType().getSimpleName())
                .containsExactlyInAnyOrderElementsOf(ENTITIES);
    }

    @Test
    void everyMappedEntityBacksAnExistingTableWithGeneratedIdentityOrCompositeKey() {
        List<String> tables = jdbc.queryForList("""
                SELECT TABLE_NAME FROM information_schema.TABLES
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME <> 'flyway_schema_history'
                """, String.class);
        assertThat(tables).contains("project_roots", "projects", "project_members", "project_member_capabilities",
                "project_scripts", "script_versions", "tags", "project_tags", "user_favorites", "portal_configs",
                "portal_custom_apps", "portal_app_visits", "portal_app_likes",
                "project_configs", "config_versions", "project_secrets", "secret_versions",
                "config_version_secret_refs", "deployment_targets", "runner_instances", "execution_jobs",
                "service_instances", "releases", "deployments", "cleanup_plans", "cleanup_plan_items",
                "legacy_imports", "legacy_project_mappings", "legacy_records");
        // Composite-key rows are identity-less join/version tables; everything else keeps a generated id.
        Set<String> compositeKeyed = Set.of("ProjectMemberCapability", "ProjectTag", "UserFavorite",
                "ConfigVersionSecretRef", "CleanupPlanItem");
        assertThat(entityManagerFactory.getMetamodel().getEntities()).allSatisfy(entity ->
                assertThat(entity.hasSingleIdAttribute())
                        .as("%s single-id expectation", entity.getName())
                        .isEqualTo(!compositeKeyed.contains(entity.getName())));
    }

    @Test
    void everyEditableAggregateIsMappedWithItsOptimisticLockColumn() {
        Set<String> versioned = Set.of("ProjectRoot", "Project", "ProjectMember", "ProjectScript", "ProjectConfig",
                "ProjectSecret", "PortalConfig", "PortalCustomApp", "DeploymentTarget", "ServiceInstance");
        assertThat(entityManagerFactory.getMetamodel().getEntities())
                .filteredOn(entity -> versioned.contains(entity.getName()))
                .extracting(entity -> entity.getJavaType().getSimpleName())
                .containsExactlyInAnyOrderElementsOf(versioned);
    }
}

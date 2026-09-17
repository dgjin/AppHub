package dev.apphub.core.authorization;

import dev.apphub.core.error.DomainException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ProjectPolicyTest {
    private static final Map<ProjectRole, Set<ProjectAction>> ROLE_ACTIONS = Map.of(
            ProjectRole.VIEWER, Set.of(ProjectAction.VIEW),
            ProjectRole.OPERATOR, Set.of(ProjectAction.VIEW, ProjectAction.RUN,
                    ProjectAction.STOP, ProjectAction.USE_SECRET),
            ProjectRole.MAINTAINER, Set.of(ProjectAction.VIEW, ProjectAction.RUN,
                    ProjectAction.STOP, ProjectAction.EDIT, ProjectAction.USE_SECRET,
                    ProjectAction.MANAGE_SECRET, ProjectAction.REVEAL_SECRET,
                    ProjectAction.DEPLOY_NONPROD, ProjectAction.DEPLOY_PROD, ProjectAction.CLEANUP));

    private static final Map<ProjectAction, Capability> REQUIRED_CAPABILITIES = Map.of(
            ProjectAction.USE_SECRET, Capability.SECRET_USE,
            ProjectAction.MANAGE_SECRET, Capability.SECRET_MANAGE,
            ProjectAction.REVEAL_SECRET, Capability.SECRET_REVEAL,
            ProjectAction.DEPLOY_NONPROD, Capability.DEPLOY_NONPROD,
            ProjectAction.DEPLOY_PROD, Capability.DEPLOY_PROD,
            ProjectAction.CLEANUP, Capability.CLEANUP);

    @ParameterizedTest
    @MethodSource("policyCases")
    void enforcesEveryAccountRoleCapabilityAndActionCombination(
            boolean enabled, boolean globalAdmin, ProjectRole role,
            Set<Capability> capabilities, ProjectAction action, boolean expected) {
        assertDecision(enabled, globalAdmin, role, capabilities, action, expected);
    }

    @ParameterizedTest
    @MethodSource("accountCases")
    void rejectsNullActionAsAProgrammingErrorEvenForAdministrators(
            boolean enabled, boolean globalAdmin, ProjectRole role, Set<Capability> capabilities) {
        assertThrows(NullPointerException.class,
                () -> ProjectPolicy.allows(enabled, globalAdmin, role, capabilities, null));
        assertThrows(NullPointerException.class,
                () -> ProjectPolicy.require(enabled, globalAdmin, role, capabilities, null));
    }

    @ParameterizedTest
    @EnumSource(ProjectAction.class)
    void reevaluatesAccountDisablingAndAdministratorRevocation(ProjectAction action) {
        assertDecision(true, true, null, Set.of(), action, true);
        assertDecision(false, true, null, Set.of(), action, false);
        assertDecision(true, true, null, Set.of(), action, true);
        assertDecision(true, false, null, Set.of(), action, false);
        assertDecision(true, true, null, Set.of(), action, true);
    }

    @ParameterizedTest
    @EnumSource(value = ProjectAction.class, names = "MANAGE_MEMBERS", mode = EnumSource.Mode.EXCLUDE)
    void reevaluatesMembershipRemovalAndRoleDowngrades(ProjectAction action) {
        Set<Capability> capabilities = EnumSet.allOf(Capability.class);
        assertDecision(true, false, ProjectRole.MAINTAINER, capabilities, action, true);
        assertDecision(true, false, null, capabilities, action, false);
        assertDecision(true, false, ProjectRole.OPERATOR, capabilities, action,
                ROLE_ACTIONS.get(ProjectRole.OPERATOR).contains(action));
        assertDecision(true, false, ProjectRole.VIEWER, capabilities, action, action == ProjectAction.VIEW);
        assertDecision(true, false, ProjectRole.MAINTAINER, capabilities, action, true);
    }

    @ParameterizedTest
    @MethodSource("capabilityCases")
    void reevaluatesCapabilityRevocationWithoutCachingOrChangingTheInput(
            ProjectAction action, Capability required) {
        Set<Capability> capabilities = EnumSet.allOf(Capability.class);
        assertDecision(true, false, ProjectRole.MAINTAINER, capabilities, action, true);
        assertThat(capabilities).isEqualTo(EnumSet.allOf(Capability.class));

        capabilities.remove(required);
        assertDecision(true, false, ProjectRole.MAINTAINER, capabilities, action, false);
        assertThat(capabilities).doesNotContain(required);

        capabilities.clear();
        assertDecision(true, false, ProjectRole.MAINTAINER, capabilities, action, false);
        capabilities.add(required);
        assertDecision(true, false, ProjectRole.MAINTAINER, capabilities, action, true);
        assertThat(capabilities).containsExactly(required);
    }

    static Stream<Arguments> policyCases() {
        List<Arguments> cases = new ArrayList<>();
        for (boolean enabled : new boolean[]{false, true}) {
            for (boolean globalAdmin : new boolean[]{false, true}) {
                for (ProjectRole role : roles()) {
                    for (Set<Capability> capabilities : capabilitySets()) {
                        for (ProjectAction action : ProjectAction.values()) {
                            Capability required = REQUIRED_CAPABILITIES.get(action);
                            boolean roleAllows = role != null && ROLE_ACTIONS.get(role).contains(action);
                            boolean capabilityAllows = required == null
                                    || capabilities != null && capabilities.contains(required);
                            boolean expected = enabled && (globalAdmin || roleAllows && capabilityAllows);
                            cases.add(Arguments.of(enabled, globalAdmin, role, capabilities, action, expected));
                        }
                    }
                }
            }
        }
        return cases.stream();
    }

    static Stream<Arguments> accountCases() {
        List<Arguments> cases = new ArrayList<>();
        for (boolean enabled : new boolean[]{false, true}) {
            for (boolean globalAdmin : new boolean[]{false, true}) {
                for (ProjectRole role : roles()) {
                    for (Set<Capability> capabilities : capabilitySets()) {
                        cases.add(Arguments.of(enabled, globalAdmin, role, capabilities));
                    }
                }
            }
        }
        return cases.stream();
    }

    static Stream<Arguments> capabilityCases() {
        return REQUIRED_CAPABILITIES.entrySet().stream()
                .map(entry -> Arguments.of(entry.getKey(), entry.getValue()));
    }

    private static ProjectRole[] roles() {
        return new ProjectRole[]{null, ProjectRole.VIEWER, ProjectRole.OPERATOR, ProjectRole.MAINTAINER};
    }

    private static List<Set<Capability>> capabilitySets() {
        List<Set<Capability>> sets = new ArrayList<>();
        sets.add(null);
        Capability[] capabilities = Capability.values();
        for (int mask = 0; mask < (1 << capabilities.length); mask++) {
            Set<Capability> granted = EnumSet.noneOf(Capability.class);
            for (int bit = 0; bit < capabilities.length; bit++) {
                if ((mask & (1 << bit)) != 0) {
                    granted.add(capabilities[bit]);
                }
            }
            sets.add(Set.copyOf(granted));
        }
        return sets;
    }

    private static void assertDecision(boolean enabled, boolean globalAdmin, ProjectRole role,
                                       Set<Capability> capabilities, ProjectAction action, boolean expected) {
        assertThat(ProjectPolicy.allows(enabled, globalAdmin, role, capabilities, action)).isEqualTo(expected);
        if (expected) {
            ProjectPolicy.require(enabled, globalAdmin, role, capabilities, action);
        } else {
            DomainException error = assertThrows(DomainException.class,
                    () -> ProjectPolicy.require(enabled, globalAdmin, role, capabilities, action));
            assertThat(error.getStatus()).isEqualTo(403);
            assertThat(error.getCode()).isEqualTo("FORBIDDEN");
            assertThat(error.getMessage()).isEqualTo("Project action is not permitted");
        }
    }
}

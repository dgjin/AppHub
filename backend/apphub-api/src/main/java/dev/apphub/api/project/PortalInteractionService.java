package dev.apphub.api.project;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.authorization.ProjectAction;
import dev.apphub.core.authorization.ProjectAuthorizationService;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.project.PortalAppLike;
import dev.apphub.core.project.PortalAppLikeRepository;
import dev.apphub.core.project.PortalCustomApp;
import dev.apphub.core.project.PortalCustomAppRepository;
import dev.apphub.core.project.PortalVisit;
import dev.apphub.core.project.PortalVisitRepository;
import dev.apphub.core.project.Project;
import dev.apphub.core.project.ProjectRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Visit and like records for portal targets: real appended observations scoped to the caller's
 * current visibility. Interaction data is display state, never authorization or ranking privilege.
 */
@Service
public class PortalInteractionService {
    /** The contract caps the interaction list; the same bound applies to each underlying query. */
    private static final int MAX_INTERACTIONS = 1000;

    private final ProjectRepository projects;
    private final PortalCustomAppRepository customApps;
    private final PortalVisitRepository visits;
    private final PortalAppLikeRepository likes;
    private final ProjectAuthorizationService authorization;
    private final ActorService actors;

    public PortalInteractionService(ProjectRepository projects, PortalCustomAppRepository customApps,
                                    PortalVisitRepository visits, PortalAppLikeRepository likes,
                                    ProjectAuthorizationService authorization, ActorService actors) {
        this.projects = projects;
        this.customApps = customApps;
        this.visits = visits;
        this.likes = likes;
        this.authorization = authorization;
        this.actors = actors;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void recordProjectVisit(long projectId) {
        Long actorId = actors.currentUserId();
        authorization.require(actorId, projectId, ProjectAction.VIEW);
        requireOpenableProject(projectId);
        visits.save(PortalVisit.forProject(projectId, actorId));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void recordCustomAppVisit(long customAppId) {
        Long actorId = actors.currentUserId();
        requireApp(customAppId);
        visits.save(PortalVisit.forCustomApp(customAppId, actorId));
    }

    /** Idempotent boolean assignment: repeating the same value never produces additional rows. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public LikeState setProjectLike(long projectId, boolean liked) {
        Long actorId = actors.currentUserId();
        authorization.require(actorId, projectId, ProjectAction.VIEW);
        requireOpenableProject(projectId);
        boolean present = likes.findByProjectIdAndUserId(projectId, actorId).isPresent();
        if (liked && !present) {
            likes.save(PortalAppLike.forProject(projectId, actorId));
        } else if (!liked && present) {
            likes.deleteByProjectIdAndUserId(projectId, actorId);
        }
        return new LikeState("PROJECT", Long.toString(projectId), likes.countByProjectId(projectId), liked);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public LikeState setCustomAppLike(long customAppId, boolean liked) {
        Long actorId = actors.currentUserId();
        requireApp(customAppId);
        boolean present = likes.findByCustomAppIdAndUserId(customAppId, actorId).isPresent();
        if (liked && !present) {
            likes.save(PortalAppLike.forCustomApp(customAppId, actorId));
        } else if (!liked && present) {
            likes.deleteByCustomAppIdAndUserId(customAppId, actorId);
        }
        return new LikeState("CUSTOM_APP", Long.toString(customAppId), likes.countByCustomAppId(customAppId), liked);
    }

    @Transactional(readOnly = true)
    public PortalInteractionList listInteractions() {
        Long actorId = actors.currentUserId();
        boolean admin = actors.isAdmin();
        List<Project> visibleProjects = projects.findAuthorized(actorId, admin, false, null, null, null, null,
                false, PageRequest.of(0, MAX_INTERACTIONS, Sort.by("id"))).getContent();
        List<PortalCustomApp> visibleApps = customApps
                .findAllByOrderByCreatedAtDescIdDesc(PageRequest.of(0, MAX_INTERACTIONS)).getContent();

        Set<Long> projectIds = visibleProjects.stream().map(Project::getId).collect(Collectors.toSet());
        Set<Long> customAppIds = visibleApps.stream().map(PortalCustomApp::getId).collect(Collectors.toSet());
        Map<Long, Long> projectVisitTotals = projectIds.isEmpty() ? Map.of()
                : visitTotals(visits.countByProjectIds(projectIds));
        Map<Long, Long> appVisitTotals = customAppIds.isEmpty() ? Map.of()
                : visitTotals(visits.countByCustomAppIds(customAppIds));
        Map<Long, Long> projectLikeTotals = projectIds.isEmpty() ? Map.of()
                : likeTotals(likes.countByProjectIds(projectIds));
        Map<Long, Long> appLikeTotals = customAppIds.isEmpty() ? Map.of()
                : likeTotals(likes.countByCustomAppIds(customAppIds));

        Set<Long> myLikedProjects = new HashSet<>();
        Set<Long> myLikedApps = new HashSet<>();
        for (PortalAppLike like : likes.findByUserId(actorId)) {
            if (like.getProjectId() != null) {
                myLikedProjects.add(like.getProjectId());
            } else {
                myLikedApps.add(like.getCustomAppId());
            }
        }
        Map<Long, MyVisits> myProjectVisits = new HashMap<>();
        Map<Long, MyVisits> myAppVisits = new HashMap<>();
        for (PortalVisit visit : visits.findByUserId(actorId)) {
            if (visit.getProjectId() != null) {
                myProjectVisits.computeIfAbsent(visit.getProjectId(), key -> new MyVisits()).add(visit.getVisitedAt());
            } else {
                myAppVisits.computeIfAbsent(visit.getCustomAppId(), key -> new MyVisits()).add(visit.getVisitedAt());
            }
        }

        List<PortalInteraction> rows = new ArrayList<>();
        for (Project project : visibleProjects) {
            Long id = project.getId();
            rows.add(new PortalInteraction("PROJECT", id.toString(), projectLikeTotals.getOrDefault(id, 0L),
                    myLikedProjects.contains(id), projectVisitTotals.getOrDefault(id, 0L),
                    myCount(myProjectVisits, id), myLastAt(myProjectVisits, id)));
        }
        for (PortalCustomApp app : visibleApps) {
            Long id = app.getId();
            rows.add(new PortalInteraction("CUSTOM_APP", id.toString(), appLikeTotals.getOrDefault(id, 0L),
                    myLikedApps.contains(id), appVisitTotals.getOrDefault(id, 0L),
                    myCount(myAppVisits, id), myLastAt(myAppVisits, id)));
        }
        rows.sort(Comparator
                .comparing(PortalInteraction::myLastVisitedAt,
                        Comparator.nullsLast(Comparator.<Instant>reverseOrder()))
                .thenComparing(PortalInteraction::targetKind)
                .thenComparing(row -> Long.parseLong(row.targetId())));
        return new PortalInteractionList(rows.stream().limit(MAX_INTERACTIONS).toList());
    }

    private static Map<Long, Long> visitTotals(List<PortalVisitRepository.TargetVisitTotal> rows) {
        Map<Long, Long> totals = new HashMap<>();
        for (PortalVisitRepository.TargetVisitTotal row : rows) {
            totals.put(row.getTargetId(), row.getVisitCount());
        }
        return totals;
    }

    private static Map<Long, Long> likeTotals(List<PortalAppLikeRepository.TargetLikeTotal> rows) {
        Map<Long, Long> totals = new HashMap<>();
        for (PortalAppLikeRepository.TargetLikeTotal row : rows) {
            totals.put(row.getTargetId(), row.getLikeCount());
        }
        return totals;
    }

    private static long myCount(Map<Long, MyVisits> visits, Long targetId) {
        MyVisits mine = visits.get(targetId);
        return mine == null ? 0 : mine.count;
    }

    private static Instant myLastAt(Map<Long, MyVisits> visits, Long targetId) {
        MyVisits mine = visits.get(targetId);
        return mine == null ? null : mine.lastAt;
    }

    /** Missing, archived and unauthorized projects are indistinguishable from each other: all are 404. */
    private void requireOpenableProject(long projectId) {
        Project project = projects.findById(projectId)
                .orElseThrow(PortalInteractionService::projectNotFound);
        if (project.isArchived()) {
            throw projectNotFound();
        }
    }

    private PortalCustomApp requireApp(long customAppId) {
        return customApps.findById(customAppId)
                .orElseThrow(() -> new DomainException(404, "CUSTOM_APP_NOT_FOUND", "The custom app was not found."));
    }

    private static DomainException projectNotFound() {
        return new DomainException(404, "PROJECT_NOT_FOUND", "The project was not found.");
    }

    private static final class MyVisits {
        private long count;
        private Instant lastAt;

        void add(Instant visitedAt) {
            count++;
            if (lastAt == null || visitedAt.isAfter(lastAt)) {
                lastAt = visitedAt;
            }
        }
    }

    public record LikeState(String targetKind, String targetId, long likeCount, boolean likedByMe) {
    }

    public record PortalInteraction(String targetKind, String targetId, long likeCount, boolean likedByMe,
                                    long visitCount, long myVisitCount, Instant myLastVisitedAt) {
    }

    public record PortalInteractionList(List<PortalInteraction> items) {
    }
}

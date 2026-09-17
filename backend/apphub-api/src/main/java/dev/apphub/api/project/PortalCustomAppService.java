package dev.apphub.api.project;

import dev.apphub.api.security.ActorService;
import dev.apphub.core.audit.AuditService;
import dev.apphub.core.error.DomainException;
import dev.apphub.core.project.PortalCustomApp;
import dev.apphub.core.project.PortalCustomAppRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * Manually registered shared portal entries: display metadata for every enabled account, managed by
 * global administrators. The url is a browser navigation target; the server never fetches it.
 */
@Service
public class PortalCustomAppService {
    /** 512 KiB, the same ceiling the database CHECK and the contract enforce. */
    private static final int MAX_ICON_BYTES = 524288;
    private static final int MAX_PAGE_SIZE = 100;

    private static final byte[] PNG_MAGIC = {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
    private static final byte[] JPEG_MAGIC = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    private static final byte[] GIF87A_MAGIC = {'G', 'I', 'F', '8', '7', 'a'};
    private static final byte[] GIF89A_MAGIC = {'G', 'I', 'F', '8', '9', 'a'};
    private static final byte[] RIFF_MAGIC = {'R', 'I', 'F', 'F'};
    private static final byte[] ICO_MAGIC = {0x00, 0x00, 0x01, 0x00};

    private final PortalCustomAppRepository apps;
    private final ActorService actors;
    private final AuditService audit;

    public PortalCustomAppService(PortalCustomAppRepository apps, ActorService actors, AuditService audit) {
        this.apps = apps;
        this.actors = actors;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public CustomAppPage list(int page, int size, String category) {
        actors.currentUserId();
        PageRequest request = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), MAX_PAGE_SIZE));
        Page<PortalCustomApp> result = category == null || category.isBlank()
                ? apps.findAllByOrderByCreatedAtDescIdDesc(request)
                : apps.findByCategoryOrderByCreatedAtDescIdDesc(category.trim(), request);
        return new CustomAppPage(result.getContent().stream().map(CustomApp::from).toList(),
                page, size, result.getTotalElements());
    }

    @Transactional(readOnly = true)
    public CustomApp get(long customAppId) {
        actors.currentUserId();
        return CustomApp.from(requireApp(customAppId));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CustomApp create(CreateInput input, String traceId) {
        actors.requireAdmin();
        Long actorId = actors.currentUserId();
        PortalCustomApp app = new PortalCustomApp(input.name().trim(), input.description(),
                PortalLinks.required(input.url(), "url"), actorId);
        app.setCategory(trimmedCategory(input.category()));
        applyCreateIcon(app, input.iconType(), input.iconUrl());
        PortalCustomApp saved = apps.saveAndFlush(app);
        audit.record(actorId, null, "PORTAL_CUSTOM_APP_CREATE", "PORTAL_CUSTOM_APP", saved.getId().toString(),
                "SUCCESS", "Registered a manually published portal app.", traceId);
        return CustomApp.from(saved);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CustomApp update(long customAppId, UpdateInput input, long expectedVersion, String traceId) {
        actors.requireAdmin();
        Long actorId = actors.currentUserId();
        if (input.version() == null) {
            throw new DomainException(400, "INVALID_REQUEST", "version is required in the body.");
        }
        PortalCustomApp app = requireApp(customAppId);
        // The header precondition is evaluated before the body version so a stale request is 412.
        if (app.getVersion() != expectedVersion) {
            throw new DomainException(412, "PRECONDITION_FAILED",
                    "The custom app version does not match the If-Match header.");
        }
        if (app.getVersion() != input.version()) {
            throw new DomainException(409, "CONFLICT", "The custom app changed; reload it before saving.");
        }
        app.setName(input.name().trim());
        app.setDescription(input.description());
        app.setUrl(PortalLinks.required(input.url(), "url"));
        app.setCategory(trimmedCategory(input.category()));
        applyUpdateIcon(app, input.iconType(), input.iconUrl());
        PortalCustomApp saved = apps.saveAndFlush(app);
        audit.record(actorId, null, "PORTAL_CUSTOM_APP_UPDATE", "PORTAL_CUSTOM_APP", saved.getId().toString(),
                "SUCCESS", "Updated a manually registered portal app.", traceId);
        return CustomApp.from(saved);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CustomApp uploadIcon(long customAppId, String declaredContentType, byte[] bytes, long expectedVersion,
                                String traceId) {
        actors.requireAdmin();
        Long actorId = actors.currentUserId();
        PortalCustomApp app = requireApp(customAppId);
        if (app.getVersion() != expectedVersion) {
            throw new DomainException(412, "PRECONDITION_FAILED",
                    "The custom app version does not match the If-Match header.");
        }
        byte[] data = bytes == null ? new byte[0] : bytes;
        if (data.length > MAX_ICON_BYTES) {
            throw new DomainException(413, "PAYLOAD_TOO_LARGE", "Icon bytes may not exceed 512 KiB.");
        }
        String detected = detectImageType(data);
        if (detected == null || !detected.equals(normalizeMediaType(declaredContentType))) {
            throw new DomainException(415, "UNSUPPORTED_MEDIA_TYPE",
                    "The icon must be a PNG, JPEG, WebP, GIF or ICO image matching its declared media type.");
        }
        app.useUploadedIcon(detected, data);
        PortalCustomApp saved = apps.saveAndFlush(app);
        audit.record(actorId, null, "PORTAL_CUSTOM_APP_ICON", "PORTAL_CUSTOM_APP", saved.getId().toString(),
                "SUCCESS", "Stored uploaded icon bytes for a custom app.", traceId);
        return CustomApp.from(saved);
    }

    @Transactional(readOnly = true)
    public IconView readIcon(long customAppId) {
        actors.currentUserId();
        PortalCustomApp app = requireApp(customAppId);
        if (!"UPLOAD".equals(app.getIconType()) || app.getIconContentType() == null || app.getIconBytes() == null) {
            throw new DomainException(404, "ICON_NOT_FOUND", "This custom app has no uploaded icon.");
        }
        return new IconView(app.getIconContentType(), app.getIconBytes());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void delete(long customAppId, long expectedVersion, String traceId) {
        actors.requireAdmin();
        Long actorId = actors.currentUserId();
        PortalCustomApp app = requireApp(customAppId);
        if (app.getVersion() != expectedVersion) {
            throw new DomainException(412, "PRECONDITION_FAILED",
                    "The custom app version does not match the If-Match header.");
        }
        apps.delete(app);
        audit.record(actorId, null, "PORTAL_CUSTOM_APP_DELETE", "PORTAL_CUSTOM_APP", Long.toString(customAppId),
                "SUCCESS", "Deleted a manually registered portal app.", traceId);
    }

    /** Create defaults the icon source to AUTO; URL requires a link and AUTO forbids one. */
    private static void applyCreateIcon(PortalCustomApp app, String iconType, String iconUrl) {
        if (iconType == null || "AUTO".equals(iconType)) {
            requireNoIconUrl(iconUrl);
            return;
        }
        if ("URL".equals(iconType)) {
            app.useLinkedIcon(PortalLinks.required(iconUrl, "iconUrl"));
            return;
        }
        throw new DomainException(400, "INVALID_REQUEST",
                "iconType must be AUTO or URL; uploaded icons are set through the icon endpoint.");
    }

    /**
     * An explicit AUTO/URL switches the icon and clears previously uploaded bytes. An absent iconType
     * keeps the current icon, which is the only way to edit metadata without losing an upload.
     */
    private static void applyUpdateIcon(PortalCustomApp app, String iconType, String iconUrl) {
        if (iconType == null) {
            requireNoIconUrl(iconUrl);
            return;
        }
        switch (iconType) {
            case "AUTO" -> {
                requireNoIconUrl(iconUrl);
                app.useAutomaticIcon();
            }
            case "URL" -> app.useLinkedIcon(PortalLinks.required(iconUrl, "iconUrl"));
            default -> throw new DomainException(400, "INVALID_REQUEST",
                    "iconType must be AUTO or URL; uploaded icons are set through the icon endpoint.");
        }
    }

    private static void requireNoIconUrl(String iconUrl) {
        if (iconUrl != null && !iconUrl.isBlank()) {
            throw new DomainException(400, "INVALID_REQUEST", "iconUrl is only allowed with iconType URL.");
        }
    }

    private static String trimmedCategory(String category) {
        return category == null ? "" : category.trim();
    }

    /** Magic-number detection; SVG and other scriptable formats never match. */
    private static String detectImageType(byte[] data) {
        if (startsWith(data, PNG_MAGIC)) {
            return "image/png";
        }
        if (startsWith(data, JPEG_MAGIC)) {
            return "image/jpeg";
        }
        if (startsWith(data, GIF87A_MAGIC) || startsWith(data, GIF89A_MAGIC)) {
            return "image/gif";
        }
        if (startsWith(data, RIFF_MAGIC) && data.length >= 12
                && data[8] == 'W' && data[9] == 'E' && data[10] == 'B' && data[11] == 'P') {
            return "image/webp";
        }
        if (startsWith(data, ICO_MAGIC)) {
            return "image/x-icon";
        }
        return null;
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static String normalizeMediaType(String declared) {
        if (declared == null) {
            return null;
        }
        int semicolon = declared.indexOf(';');
        String base = (semicolon < 0 ? declared : declared.substring(0, semicolon)).trim()
                .toLowerCase(Locale.ROOT);
        return base.isEmpty() ? null : base;
    }

    private PortalCustomApp requireApp(long customAppId) {
        return apps.findById(customAppId)
                .orElseThrow(() -> new DomainException(404, "CUSTOM_APP_NOT_FOUND", "The custom app was not found."));
    }

    public record CreateInput(String name, String description, String url, String category, String iconType,
                              String iconUrl) {
    }

    public record UpdateInput(String name, String description, String url, String category, String iconType,
                              String iconUrl, Long version) {
    }

    public record IconView(String contentType, byte[] bytes) {
    }

    public record CustomApp(String id, String name, String description, String url, String category, String iconType,
                            String iconUrl, long version, String createdBy, Instant createdAt, Instant updatedAt) {
        static CustomApp from(PortalCustomApp app) {
            return new CustomApp(app.getId().toString(), app.getName(), app.getDescription(), app.getUrl(),
                    app.getCategory(), app.getIconType(), app.getIconUrl(), app.getVersion(),
                    app.getCreatedBy().toString(), app.getCreatedAt(), app.getUpdatedAt());
        }
    }

    public record CustomAppPage(List<CustomApp> items, int page, int size, long total) {
    }
}

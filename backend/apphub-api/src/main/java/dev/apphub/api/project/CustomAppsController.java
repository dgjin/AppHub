package dev.apphub.api.project;

import dev.apphub.api.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

@RestController
@RequestMapping("/api/v1/portal/custom-apps")
public class CustomAppsController {
    private final PortalCustomAppService customApps;

    public CustomAppsController(PortalCustomAppService customApps) {
        this.customApps = customApps;
    }

    @GetMapping
    PortalCustomAppService.CustomAppPage list(@RequestParam(defaultValue = "0") @Min(0) int page,
                                              @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
                                              @RequestParam(required = false) @Size(min = 1, max = 64)
                                              String category) {
        return customApps.list(page, size, category);
    }

    @PostMapping
    ResponseEntity<PortalCustomAppService.CustomApp> create(@Valid @RequestBody CreateCustomAppBody body,
                                                            HttpServletRequest request) {
        PortalCustomAppService.CustomApp created = customApps.create(new PortalCustomAppService.CreateInput(
                body.name(), body.description(), body.url(), body.category(), body.iconType(), body.iconUrl()),
                TraceIdFilter.traceId(request));
        return ResponseEntity.created(URI.create("/api/v1/portal/custom-apps/" + created.id()))
                .eTag(EntityTags.format(created.version()))
                .body(created);
    }

    @GetMapping("/{customAppId}")
    ResponseEntity<PortalCustomAppService.CustomApp> get(@PathVariable @Min(1) long customAppId) {
        PortalCustomAppService.CustomApp app = customApps.get(customAppId);
        return ResponseEntity.ok().eTag(EntityTags.format(app.version())).body(app);
    }

    @PutMapping("/{customAppId}")
    ResponseEntity<PortalCustomAppService.CustomApp> update(@PathVariable @Min(1) long customAppId,
                                                            @Valid @RequestBody UpdateCustomAppBody body,
                                                            @RequestHeader(value = "If-Match", required = false)
                                                            String ifMatch,
                                                            HttpServletRequest request) {
        PortalCustomAppService.CustomApp updated = customApps.update(customAppId,
                new PortalCustomAppService.UpdateInput(body.name(), body.description(), body.url(), body.category(),
                        body.iconType(), body.iconUrl(), body.version()),
                EntityTags.require(ifMatch), TraceIdFilter.traceId(request));
        return ResponseEntity.ok().eTag(EntityTags.format(updated.version())).body(updated);
    }

    @DeleteMapping("/{customAppId}")
    ResponseEntity<Void> delete(@PathVariable @Min(1) long customAppId,
                                @RequestHeader(value = "If-Match", required = false) String ifMatch,
                                HttpServletRequest request) {
        customApps.delete(customAppId, EntityTags.require(ifMatch), TraceIdFilter.traceId(request));
        return ResponseEntity.noContent().build();
    }

    /** Only present while iconType is UPLOAD; the stored media type is authoritative. */
    @GetMapping("/{customAppId}/icon")
    ResponseEntity<byte[]> icon(@PathVariable @Min(1) long customAppId) {
        PortalCustomAppService.IconView icon = customApps.readIcon(customAppId);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(icon.contentType()))
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .body(icon.bytes());
    }

    /** Raw image bytes only; the consumes whitelist refuses anything else before the body is read. */
    @PutMapping(path = "/{customAppId}/icon", consumes = {"image/png", "image/jpeg", "image/webp",
            "image/gif", "image/x-icon"})
    ResponseEntity<PortalCustomAppService.CustomApp> uploadIcon(@PathVariable @Min(1) long customAppId,
                                                                @RequestHeader(value = "If-Match", required = false)
                                                                String ifMatch,
                                                                @RequestBody byte[] bytes,
                                                                HttpServletRequest request) {
        PortalCustomAppService.CustomApp updated = customApps.uploadIcon(customAppId, request.getContentType(),
                bytes, EntityTags.require(ifMatch), TraceIdFilter.traceId(request));
        return ResponseEntity.ok().eTag(EntityTags.format(updated.version())).body(updated);
    }

    public record CreateCustomAppBody(@NotBlank @Size(max = 200) String name,
                                      @NotBlank @Size(max = 4000) String description,
                                      @NotBlank @Size(max = 2048) String url,
                                      @Size(max = 64) String category,
                                      @Pattern(regexp = "AUTO|URL") String iconType,
                                      @Size(max = 2048) String iconUrl) {
    }

    public record UpdateCustomAppBody(@NotBlank @Size(max = 200) String name,
                                      @NotBlank @Size(max = 4000) String description,
                                      @NotBlank @Size(max = 2048) String url,
                                      @Size(max = 64) String category,
                                      @Pattern(regexp = "AUTO|URL") String iconType,
                                      @Size(max = 2048) String iconUrl,
                                      @Min(0) Long version) {
    }
}

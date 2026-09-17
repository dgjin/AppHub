package dev.apphub.api.project;

import dev.apphub.api.web.TraceIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

@RestController
@RequestMapping("/api/v1/roots")
public class RootsController {
    private final RootService roots;
    private final ScanService scans;

    public RootsController(RootService roots, ScanService scans) {
        this.roots = roots;
        this.scans = scans;
    }

    @GetMapping
    RootService.RootPage list(@RequestParam(defaultValue = "0") @Min(0) int page,
                              @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return roots.list(page, size);
    }

    @PostMapping
    ResponseEntity<RootService.Root> create(@Valid @RequestBody CreateRoot body, HttpServletRequest request) {
        RootService.Root root = roots.create(new RootService.CreateRootRequest(body.name(), body.path()),
                TraceIdFilter.traceId(request));
        return ResponseEntity.created(URI.create("/api/v1/roots/" + root.id())).body(root);
    }

    @PostMapping("/{rootId}/scans")
    ResponseEntity<ScanService.TaskAccepted> scan(@PathVariable @Min(1) long rootId,
                                                  @RequestHeader(value = "Idempotency-Key", required = false)
                                                  String idempotencyKey,
                                                  HttpServletRequest request) {
        return ResponseEntity.accepted()
                .body(scans.scan(rootId, idempotencyKey, TraceIdFilter.traceId(request)));
    }

    public record CreateRoot(@NotBlank @Size(max = 100) String name, @NotBlank @Size(max = 4096) String path) {
    }
}

package dev.apphub.api.identity;

import dev.apphub.api.web.TraceIdFilter;
import dev.apphub.core.error.DomainException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import java.net.URI;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/users")
public class AdminUsersController {
    private final UserManagementService users;

    public AdminUsersController(UserManagementService users) {
        this.users = users;
    }

    @GetMapping
    UserManagementService.UserPage list(
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            @RequestParam(defaultValue = "username") String sort,
            @RequestParam(defaultValue = "asc") @Pattern(regexp = "asc|desc") String direction) {
        return users.list(page, size, sort, direction);
    }

    @PostMapping
    ResponseEntity<AdminUser> create(@Valid @RequestBody CreateUserRequest input, HttpServletRequest request) {
        AdminUser user = users.create(input, TraceIdFilter.traceId(request));
        return ResponseEntity.created(URI.create("/api/v1/admin/users/" + user.id()))
                .eTag(Long.toString(user.version())).body(user);
    }

    @PutMapping("/{userId}")
    ResponseEntity<AdminUser> update(@PathVariable @Min(1) Long userId, @Valid @RequestBody UpdateUserRequest input,
                                     @RequestHeader("If-Match") String ifMatch, HttpServletRequest request) {
        AdminUser user = users.update(userId, input, expectedVersion(ifMatch), TraceIdFilter.traceId(request));
        return ResponseEntity.ok().eTag(Long.toString(user.version())).body(user);
    }

    private static long expectedVersion(String value) {
        if (value != null && value.matches("\"(0|[1-9][0-9]{0,18})\"")) {
            try {
                return Long.parseLong(value.substring(1, value.length() - 1));
            } catch (NumberFormatException ignored) {
                // A syntactically valid 19-digit version can exceed a signed BIGINT.
            }
        }
        throw new DomainException(400, "INVALID_REQUEST", "If-Match must contain one quoted nonnegative account version.");
    }
}

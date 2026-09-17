package dev.apphub.api.identity;

import dev.apphub.api.security.ActorService;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    private final ActorService actors;

    public AuthController(ActorService actors) {
        this.actors = actors;
    }

    @GetMapping("/csrf")
    CsrfResponse csrf(CsrfToken csrfToken) {
        return new CsrfResponse(csrfToken.getToken(), csrfToken.getHeaderName());
    }

    @GetMapping("/me")
    UserSummary me() {
        return UserSummary.from(actors.currentUser());
    }

    public record CsrfResponse(String token, String headerName) { }
}

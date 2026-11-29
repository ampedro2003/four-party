package dev.fourparty.neobank.auth;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.neobank.web.ApiTime;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** {@code POST /v1/sessions}: log in. No Idempotency-Key: logging in creates no server state. */
@RestController
public class SessionController {

    private final SessionService sessions;

    public SessionController(SessionService sessions) {
        this.sessions = sessions;
    }

    public record LogInRequest(
            @NotBlank @Size(max = 254) String email,
            @NotNull @Size(max = 72) String password) {
        @Override
        public String toString() {
            return "LogInRequest[email=" + email + ", password=<hidden>]";
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record SessionResponse(String accessToken, String tokenType, String expiresAt) {}

    @PostMapping("/v1/sessions")
    public SessionResponse logIn(@Valid @RequestBody LogInRequest request) {
        TokenService.IssuedToken token = sessions.logIn(request.email(), request.password());
        return new SessionResponse(token.value(), "Bearer", ApiTime.format(token.expiresAt()));
    }
}

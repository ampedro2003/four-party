package dev.fourparty.neobank.user;

import dev.fourparty.neobank.auth.CurrentUser;
import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import dev.fourparty.neobank.idempotency.IdempotentExecutor;
import dev.fourparty.neobank.idempotency.RequestFingerprint;
import dev.fourparty.neobank.web.PublicId;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/**
 * HTTP only: parse, validate, call the service, shape the response. State-changing operations go through
 * {@link IdempotentExecutor}, which owns their transaction (key + effect + stored response together).
 */
@RestController
public class UserController {

    private static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    private final UserService users;
    private final IdempotentExecutor idempotency;
    private final JsonMapper json;

    public UserController(UserService users, IdempotentExecutor idempotency, JsonMapper json) {
        this.users = users;
        this.idempotency = idempotency;
        this.json = json;
    }

    @PostMapping("/v1/users")
    public ResponseEntity<String> signUp(
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String idempotencyKey,
            @Valid @RequestBody SignUpRequest request) {
        String hash = RequestFingerprint.of(json, "POST", "/v1/users", request.fingerprint());
        return idempotency
                .execute(
                        null, // anonymous: signup has no user yet
                        idempotencyKey,
                        hash,
                        HttpStatus.CREATED.value(),
                        () -> UserResponse.from(users.signUp(request)))
                .toResponseEntity();
    }

    /** A user found by email, as other users may see them. */
    public record UserLookup(String id, String name) {}

    @GetMapping("/v1/users/lookup")
    public UserLookup lookUp(@RequestParam(required = false) String email) {
        if (email == null || email.isBlank() || email.length() > 254) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "email is required (at most 254 characters).");
        }
        User user = users.findPayableByEmail(email);
        return new UserLookup(PublicId.encode(PublicId.USER, user.id()), user.displayName());
    }

    @GetMapping("/v1/users/me")
    public UserResponse me(@AuthenticationPrincipal Jwt jwt) {
        return UserResponse.from(users.get(CurrentUser.id(jwt)));
    }

    @PostMapping("/v1/users/me/close")
    public ResponseEntity<String> closeMe(
            @AuthenticationPrincipal Jwt jwt,
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String idempotencyKey) {
        UUID userId = CurrentUser.id(jwt);
        String hash = RequestFingerprint.of(json, "POST", "/v1/users/me/close", null);
        return idempotency
                .execute(
                        userId,
                        idempotencyKey,
                        hash,
                        HttpStatus.OK.value(),
                        () -> UserResponse.from(users.close(userId)))
                .toResponseEntity();
    }
}

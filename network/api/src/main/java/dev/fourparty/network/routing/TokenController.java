package dev.fourparty.network.routing;

import dev.fourparty.network.error.ApiException;
import dev.fourparty.network.error.ErrorCode;
import dev.fourparty.network.token.TokenService;
import dev.fourparty.network.web.ApiTime;
import dev.fourparty.network.web.PublicId;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Network tokens for acquirers (PR8, ADR 0042), on the acquirer interface. */
@RestController
public class TokenController {

    private final TokenService tokens;

    public TokenController(TokenService tokens) {
        this.tokens = tokens;
    }

    public record ProvisionRequest(
            @NotNull @Pattern(regexp = "^[A-Za-z0-9_-]{1,64}$") String requestId,

            @NotNull @Pattern(regexp = "^[0-9]{12,19}$") String pan,
            @NotNull @Min(1) @Max(12) Integer expMonth,
            @NotNull @Min(2000) @Max(2099) Integer expYear) {

        @Override
        public String toString() {
            return "ProvisionRequest[" + requestId + ", card <hidden>]";
        }
    }

    public record TokenResponse(
            String id, String token, String last4, int expMonth, int expYear, String status, String createdAt) {

        static TokenResponse from(TokenService.Token t) {
            return new TokenResponse(
                    PublicId.encode(PublicId.NETWORK_TOKEN, t.id()),
                    t.token(),
                    t.last4(),
                    t.expMonth(),
                    t.expYear(),
                    t.status(),
                    ApiTime.format(t.createdAt()));
        }
    }

    /** 201 for a new token, 200 for the same request again (the same token). */
    @PostMapping("/acquirer/v1/network-tokens")
    public ResponseEntity<TokenResponse> provision(@Valid @RequestBody ProvisionRequest body, HttpServletRequest http) {
        TokenService.Provisioned provisioned = tokens.provision(
                AcquirerKeyFilter.acquirer(http), body.requestId(), body.pan(), body.expMonth(), body.expYear());
        return ResponseEntity.status(provisioned.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                .body(TokenResponse.from(provisioned.token()));
    }

    @GetMapping("/acquirer/v1/network-tokens/{id}")
    public TokenResponse get(@PathVariable String id, HttpServletRequest http) {
        return TokenResponse.from(tokens.get(AcquirerKeyFilter.acquirer(http), decode(id)));
    }

    /** Deletes the token; it pays for nothing afterwards. Deleting again answers the same. */
    @DeleteMapping("/acquirer/v1/network-tokens/{id}")
    public TokenResponse delete(@PathVariable String id, HttpServletRequest http) {
        return TokenResponse.from(tokens.delete(AcquirerKeyFilter.acquirer(http), decode(id)));
    }

    private static UUID decode(String id) {
        return PublicId.decode(PublicId.NETWORK_TOKEN, id)
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND, "No such token."));
    }
}

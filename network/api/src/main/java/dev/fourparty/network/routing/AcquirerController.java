package dev.fourparty.network.routing;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.network.registry.Member;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** The acquirer interface (contracts/network/v1/acquirer.yaml), under {@code /acquirer}. */
@RestController
public class AcquirerController {

    private static final String MESSAGE_ID = "^[A-Za-z0-9_-]{1,64}$";

    private final RoutingService routing;

    public AcquirerController(RoutingService routing) {
        this.routing = routing;
    }

    public record Amount(
            @NotNull @Positive Long amountMinor,
            @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency) {}

    public record Merchant(
            @NotBlank @Size(max = 40) String name,
            @NotNull @Pattern(regexp = "^[0-9]{4}$") String mcc,
            @NotBlank @Size(max = 40) String city,
            @NotNull @Pattern(regexp = "^[A-Z]{2}$") String country) {}

    public record AuthorizeRequest(
            @NotNull @Pattern(regexp = MESSAGE_ID) String messageId,
            @NotNull @Pattern(regexp = "^[0-9]{6}$") String stan,
            @NotNull @Pattern(regexp = "^[0-9A-Z]{12}$") String rrn,
            @NotNull @Pattern(regexp = "^[0-9]{12,19}$") String pan,
            @NotNull @Min(1) @Max(12) Integer expMonth,
            @NotNull @Min(2000) @Max(2099) Integer expYear,
            @Pattern(regexp = "^[0-9]{3,4}$") String cvv,
            @NotNull @Valid Amount amount,

            @NotNull @Pattern(regexp = "^(CHIP|CONTACTLESS|ECOMMERCE)$")
            String entryMode,

            @NotNull @Valid Merchant merchant,
            @NotNull Instant transmittedAt) {

        @Override
        public String toString() {
            return "AuthorizeRequest[" + messageId + ", card <hidden>]";
        }

        AuthorizationRequest toRequest() {
            return new AuthorizationRequest(
                    messageId,
                    stan,
                    rrn,
                    pan,
                    expMonth,
                    expYear,
                    cvv,
                    amount.amountMinor(),
                    amount.currency(),
                    entryMode,
                    merchant.name(),
                    merchant.mcc(),
                    merchant.city(),
                    merchant.country(),
                    transmittedAt,
                    false);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AuthorizeResponse(String messageId, String responseCode, String authorizationCode) {}

    public record ReverseRequest(
            @NotNull @Pattern(regexp = MESSAGE_ID) String messageId,
            @NotNull @Pattern(regexp = MESSAGE_ID) String originalMessageId,
            @NotBlank @Size(max = 32) String reason,
            @NotNull Instant transmittedAt) {}

    public record ReverseResponse(String messageId, String responseCode) {}

    @PostMapping("/acquirer/v1/authorizations")
    public AuthorizeResponse authorize(@Valid @RequestBody AuthorizeRequest body, HttpServletRequest http) {
        RoutingService.Answer answer = routing.authorize(AcquirerKeyFilter.acquirer(http), body.toRequest());
        return new AuthorizeResponse(answer.messageId(), answer.responseCode(), answer.authorizationCode());
    }

    @PostMapping("/acquirer/v1/reversals")
    public ReverseResponse reverse(@Valid @RequestBody ReverseRequest body, HttpServletRequest http) {
        Member acquirer = AcquirerKeyFilter.acquirer(http);
        RoutingService.Answer answer =
                routing.reverse(acquirer, body.messageId(), body.originalMessageId(), body.reason());
        return new ReverseResponse(answer.messageId(), answer.responseCode());
    }
}

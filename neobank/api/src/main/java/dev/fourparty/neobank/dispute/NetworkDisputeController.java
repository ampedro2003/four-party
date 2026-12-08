package dev.fourparty.neobank.dispute;

import dev.fourparty.neobank.error.ApiException;
import dev.fourparty.neobank.error.ErrorCode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** Dispute updates on the issuer interface ({@code POST /network/v1/dispute-updates}, issuer.yaml 1.4.0). */
@RestController
public class NetworkDisputeController {

    private static final String ID = "^[a-z]{2,8}_[0-9A-HJKMNP-TV-Z]{26}$";

    private final DisputeService disputes;

    public NetworkDisputeController(DisputeService disputes) {
        this.disputes = disputes;
    }

    public record Update(
            @NotNull @Pattern(regexp = ID) String updateId,
            @NotNull String event,
            @NotNull JsonNode dispute) {}

    public record Received(String updateId) {}

    /**
     * Applies the update, idempotently: the dispute only moves forward and each money record posts once.
     * An update for a dispute we don't know is acknowledged and logged for a human (retrying can't help).
     */
    @PostMapping("/network/v1/dispute-updates")
    public Received receive(@Valid @RequestBody Update update) {
        NetworkDispute dispute;
        try {
            dispute = HttpNetworkDisputeClient.parse(update.dispute());
        } catch (RuntimeException e) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "The dispute in the update is not valid.");
        }
        disputes.receive(dispute);
        return new Received(update.updateId());
    }
}

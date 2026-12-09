package dev.fourparty.neobank.authorization;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Clearing on the issuer interface ({@code POST /network/v1/clearing-batches}, issuer.yaml 1.1.0; ADR
 * 0028). Answers 200 only once every record is applied; otherwise the network sends the batch again.
 */
@RestController
public class NetworkClearingController {

    private static final String MESSAGE_ID = "^[A-Za-z0-9_-]{1,64}$";
    private static final String ID = "^[a-z]{2,8}_[0-9A-HJKMNP-TV-Z]{26}$";

    private final ClearingService clearing;

    public NetworkClearingController(ClearingService clearing) {
        this.clearing = clearing;
    }

    public record Amount(
            @NotNull @Positive Long amountMinor,
            @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency) {}

    public record Merchant(
            @NotNull @Size(max = 40) String name,
            @NotNull @Pattern(regexp = "^[0-9]{4}$") String mcc) {}

    public record Record(
            @NotNull @Pattern(regexp = ID) String clearingId,
            @NotNull @Pattern(regexp = MESSAGE_ID) String originalMessageId,
            @NotNull @Pattern(regexp = "^[0-9A-Z]{6}$") String authorizationCode,
            @NotNull @Valid Amount amount,
            @NotBlank @Size(max = 32) String acquirerId,
            @NotNull @Valid Merchant merchant,
            @NotNull java.time.Instant clearedAt,
            @Pattern(regexp = "^(SALE|REFUND)$") String type) {}

    public record Batch(
            @NotNull @Pattern(regexp = MESSAGE_ID) String batchId,
            @NotNull @Size(min = 1, max = 500) List<@NotNull @Valid Record> records) {}

    public record BatchResponse(String batchId) {}

    @PostMapping("/network/v1/clearing-batches")
    public BatchResponse apply(@Valid @RequestBody Batch batch) {
        clearing.apply(
                batch.batchId(),
                batch.records().stream()
                        .map(r -> new ClearingService.ClearingRecord(
                                r.clearingId(),
                                r.originalMessageId(),
                                r.amount().amountMinor(),
                                r.amount().currency(),
                                "REFUND".equals(r.type())))
                        .toList());
        return new BatchResponse(batch.batchId());
    }
}

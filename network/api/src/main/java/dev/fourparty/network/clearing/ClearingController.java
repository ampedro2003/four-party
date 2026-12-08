package dev.fourparty.network.clearing;

import dev.fourparty.network.routing.AcquirerKeyFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Clearing on the acquirer interface (contracts/network/v1/acquirer.yaml, C3), under {@code /acquirer}. */
@RestController
public class ClearingController {

    private static final String MESSAGE_ID = "^[A-Za-z0-9_-]{1,64}$";

    private final ClearingService clearing;

    public ClearingController(ClearingService clearing) {
        this.clearing = clearing;
    }

    public record Amount(
            @NotNull @Positive Long amountMinor,
            @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency) {}

    public record Record(
            @NotNull @Pattern(regexp = MESSAGE_ID) String recordId,
            @NotNull @Pattern(regexp = MESSAGE_ID) String originalMessageId,
            @NotNull @Valid Amount amount,
            @Pattern(regexp = "^(SALE|REFUND)$") String type) {}

    public record BatchRequest(
            @NotNull @Pattern(regexp = MESSAGE_ID) String batchId,
            @NotNull @Size(min = 1, max = 500) List<@NotNull @Valid Record> records) {}

    @PostMapping("/acquirer/v1/clearing-batches")
    public ClearingService.BatchResult submit(@Valid @RequestBody BatchRequest body, HttpServletRequest http) {
        List<ClearingService.Line> lines = body.records().stream()
                .map(r -> new ClearingService.Line(
                        r.recordId(),
                        r.originalMessageId(),
                        r.amount().amountMinor(),
                        r.amount().currency(),
                        r.type() == null ? ClearingService.Type.SALE : ClearingService.Type.valueOf(r.type())))
                .toList();
        return clearing.submit(AcquirerKeyFilter.acquirer(http), body.batchId(), lines);
    }
}

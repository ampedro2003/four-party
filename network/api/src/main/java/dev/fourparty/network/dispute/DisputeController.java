package dev.fourparty.network.dispute;

import dev.fourparty.network.error.ApiException;
import dev.fourparty.network.error.ErrorCode;
import dev.fourparty.network.routing.AcquirerKeyFilter;
import dev.fourparty.network.web.PublicId;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Disputes (ADR 0036) on three interfaces: issuers file and answer representments
 * ({@code /issuer/v1}, issuer-api.yaml), acquirers poll and answer chargebacks ({@code /acquirer/v1},
 * acquirer.yaml), the operator lists and rules ({@code /v1}, operator.yaml).
 */
@RestController
public class DisputeController {

    private static final String ID = "^[A-Za-z0-9_-]{1,64}$";

    private final DisputeService disputes;

    public DisputeController(DisputeService disputes) {
        this.disputes = disputes;
    }

    public record Amount(
            @NotNull @Positive Long amountMinor,
            @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency) {}

    public record FileRequest(
            @NotNull @Pattern(regexp = ID) String issuerDisputeId,
            @NotNull @Pattern(regexp = ID) String originalMessageId,
            @NotNull @Valid Amount amount,

            @NotNull @Pattern(regexp = "^(FRAUD|NOT_RECEIVED|NOT_AS_DESCRIBED|DUPLICATE|CANCELLED)$")
            String reasonCode,

            @Size(max = 500) String note) {}

    public record RepresentRequest(
            @NotNull @Size(min = 1, max = 4000) String evidence) {}

    public record RulingRequest(
            @NotNull @Pattern(regexp = "^(ISSUER_WON|ACQUIRER_WON)$")
            String outcome) {}

    public record Changes(List<DisputeView> data, long nextAfter) {}

    public record Listing(List<DisputeView> data) {}

    // --- Issuers.

    @PostMapping("/issuer/v1/disputes")
    public ResponseEntity<DisputeView> file(@Valid @RequestBody FileRequest body, HttpServletRequest http) {
        DisputeService.Filed filed = disputes.file(
                IssuerKeyFilter.issuer(http),
                new DisputeService.Filing(
                        body.issuerDisputeId(),
                        body.originalMessageId(),
                        body.amount().amountMinor(),
                        body.amount().currency(),
                        body.reasonCode(),
                        body.note()));
        ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.CREATED);
        if (filed.replayed()) {
            response.header("Idempotent-Replayed", "true");
        }
        return response.body(DisputeView.forIssuer(filed.dispute()));
    }

    @GetMapping("/issuer/v1/disputes/{id}")
    public DisputeView issuerDispute(@PathVariable String id, HttpServletRequest http) {
        return disputes.forIssuer(IssuerKeyFilter.issuer(http), uuid(id))
                .map(DisputeView::forIssuer)
                .orElseThrow(DisputeService::notFound);
    }

    @PostMapping("/issuer/v1/disputes/{id}/acceptance")
    public DisputeView issuerAccepts(@PathVariable String id, HttpServletRequest http) {
        return DisputeView.forIssuer(disputes.issuerAccepts(IssuerKeyFilter.issuer(http), uuid(id)));
    }

    @PostMapping("/issuer/v1/disputes/{id}/escalation")
    public DisputeView escalate(@PathVariable String id, HttpServletRequest http) {
        return DisputeView.forIssuer(disputes.escalate(IssuerKeyFilter.issuer(http), uuid(id)));
    }

    // --- Acquirers.

    @GetMapping("/acquirer/v1/disputes")
    public Changes changes(
            @RequestParam(defaultValue = "0") long after,
            @RequestParam(defaultValue = "50") int limit,
            HttpServletRequest http) {
        if (after < 0) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "after must be 0 or more.");
        }
        List<Dispute> rows = disputes.changes(AcquirerKeyFilter.acquirer(http), after, checkLimit(limit));
        long next = rows.isEmpty() ? after : rows.getLast().changeSeq();
        return new Changes(rows.stream().map(DisputeView::forAcquirer).toList(), next);
    }

    @GetMapping("/acquirer/v1/disputes/{id}")
    public DisputeView acquirerDispute(@PathVariable String id, HttpServletRequest http) {
        return disputes.forAcquirer(AcquirerKeyFilter.acquirer(http), uuid(id))
                .map(DisputeView::forAcquirer)
                .orElseThrow(DisputeService::notFound);
    }

    @PostMapping("/acquirer/v1/disputes/{id}/acceptance")
    public DisputeView acquirerAccepts(@PathVariable String id, HttpServletRequest http) {
        return DisputeView.forAcquirer(disputes.acquirerAccepts(AcquirerKeyFilter.acquirer(http), uuid(id)));
    }

    @PostMapping("/acquirer/v1/disputes/{id}/representment")
    public DisputeView represent(
            @PathVariable String id, @Valid @RequestBody RepresentRequest body, HttpServletRequest http) {
        return DisputeView.forAcquirer(disputes.represent(AcquirerKeyFilter.acquirer(http), uuid(id), body.evidence()));
    }

    // --- The operator.

    @GetMapping("/v1/disputes")
    public Listing list(@RequestParam(required = false) String status, @RequestParam(defaultValue = "50") int limit) {
        if (status != null && !status.matches("^(OPEN|REPRESENTED|ARBITRATION|CLOSED)$")) {
            throw new ApiException(
                    ErrorCode.VALIDATION_FAILED, "status must be OPEN, REPRESENTED, ARBITRATION or CLOSED.");
        }
        return new Listing(disputes.latest(status, checkLimit(limit)).stream()
                .map(DisputeView::forOperator)
                .toList());
    }

    @GetMapping("/v1/disputes/{id}")
    public DisputeView dispute(@PathVariable String id) {
        return disputes.find(uuid(id)).map(DisputeView::forOperator).orElseThrow(DisputeService::notFound);
    }

    @PostMapping("/v1/disputes/{id}/ruling")
    public DisputeView rule(@PathVariable String id, @Valid @RequestBody RulingRequest body) {
        return DisputeView.forOperator(disputes.rule(uuid(id), body.outcome()));
    }

    private static UUID uuid(String id) {
        return PublicId.decode(PublicId.DISPUTE, id).orElseThrow(DisputeService::notFound);
    }

    private static int checkLimit(int limit) {
        if (limit < 1 || limit > 200) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "limit must be between 1 and 200.");
        }
        return limit;
    }
}

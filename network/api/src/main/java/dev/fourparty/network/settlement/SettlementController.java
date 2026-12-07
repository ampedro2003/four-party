package dev.fourparty.network.settlement;

import dev.fourparty.network.error.ApiException;
import dev.fourparty.network.error.ErrorCode;
import dev.fourparty.network.routing.AcquirerKeyFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Settlement (ADR 0029): the operator closes and reads cycles ({@code /v1}, operator.yaml); acquirers
 * read their own reports ({@code /acquirer/v1}, acquirer.yaml).
 */
@RestController
public class SettlementController {

    private final SettlementService settlement;

    public SettlementController(SettlementService settlement) {
        this.settlement = settlement;
    }

    @PostMapping("/v1/settlement-cycles")
    public ResponseEntity<SettlementService.CycleView> close(
            @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 255) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED, "Send an Idempotency-Key of 1–255 characters.");
        }
        SettlementService.Closed closed = settlement.close("op-" + idempotencyKey);
        ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.CREATED);
        if (closed.replayed()) {
            response.header("Idempotent-Replayed", "true");
        }
        return response.body(closed.cycle());
    }

    @GetMapping("/v1/settlement-cycles")
    public SettlementService.Page<SettlementService.CycleView> cycles(
            @RequestParam(defaultValue = "50") int limit, @RequestParam(required = false) String cursor) {
        return settlement.cycles(checkLimit(limit), cursor);
    }

    @GetMapping("/v1/settlement-cycles/{id}")
    public SettlementService.CycleView cycle(@PathVariable String id) {
        return settlement.cycle(id);
    }

    @GetMapping("/acquirer/v1/settlement-reports")
    public SettlementService.Page<SettlementService.Report> reports(
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(required = false) String cursor,
            HttpServletRequest http) {
        return settlement.acquirerReports(AcquirerKeyFilter.acquirer(http), checkLimit(limit), cursor);
    }

    @GetMapping("/acquirer/v1/settlement-reports/{reportId}")
    public SettlementService.Report report(@PathVariable String reportId, HttpServletRequest http) {
        return settlement.acquirerReport(AcquirerKeyFilter.acquirer(http), reportId);
    }

    private static int checkLimit(int limit) {
        if (limit < 1 || limit > 200) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED, "limit must be between 1 and 200.");
        }
        return limit;
    }
}

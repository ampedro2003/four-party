package dev.fourparty.processor.settlement;

import dev.fourparty.processor.clearing.ClearingService;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Runs clearing and settlement intake now, instead of waiting for their schedules (admin.yaml 1.1.0;
 * ADR 0031). Both are safe to call at any time and concurrently with the schedules.
 */
@RestController
public class AdminSettlementController {

    private final ClearingService clearing;
    private final SettlementService settlement;

    AdminSettlementController(ClearingService clearing, SettlementService settlement) {
        this.clearing = clearing;
        this.settlement = settlement;
    }

    public record RunResponse(
            String batchId, String status, int recordCount, Integer accepted, Integer rejected, int attempts) {}

    @PostMapping("/admin/v1/clearing-runs")
    public Map<String, List<RunResponse>> runClearing() {
        return Map.of(
                "data",
                clearing.run(1, true).stream()
                        .map(r -> new RunResponse(
                                r.batchId(), r.status(), r.recordCount(), r.accepted(), r.rejected(), r.attempts()))
                        .toList());
    }

    public record BookedResponse(String reportId, String reconciliation, int payouts) {}

    @PostMapping("/admin/v1/settlement-polls")
    public Map<String, List<BookedResponse>> pollSettlement() {
        return Map.of(
                "data",
                settlement.poll().stream()
                        .map(b -> new BookedResponse(b.reportId(), b.reconciliation(), b.payouts()))
                        .toList());
    }
}

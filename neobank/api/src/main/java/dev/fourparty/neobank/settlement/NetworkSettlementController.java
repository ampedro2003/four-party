package dev.fourparty.neobank.settlement;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import java.util.List;
import java.util.stream.Stream;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** Settlement reports on the issuer interface ({@code POST /network/v1/settlement-reports}, issuer.yaml 1.4.0). */
@RestController
public class NetworkSettlementController {

    private static final String ID = "^[a-z]{2,8}_[0-9A-HJKMNP-TV-Z]{26}$";

    private final SettlementReportService reports;

    public NetworkSettlementController(SettlementReportService reports) {
        this.reports = reports;
    }

    public record Money(
            @NotNull @PositiveOrZero Long amountMinor,
            @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency) {}

    /** Gross and interchange, a report's and a line's: negative for refunds (ADR 0033). */
    public record SignedMoney(
            @NotNull Long amountMinor,
            @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency) {}

    public record Rates(
            @NotNull @Min(0) Integer interchangeBps,
            @NotNull @Min(0) Integer schemeFeeBps) {}

    public record Line(
            @NotNull @Pattern(regexp = ID) String clearingId,

            @NotNull @Pattern(regexp = "^[A-Za-z0-9_-]{1,64}$") String originalMessageId,

            @NotNull @Valid SignedMoney amount,
            @NotNull @Valid SignedMoney interchange,
            @NotNull @Valid Money schemeFee,
            // Any type: one we don't know is booked and set aside, never refused (issuer.yaml 1.4.0).
            @Pattern(regexp = "^[A-Z_]{1,32}$") String type,
            @Pattern(regexp = ID) String disputeId) {}

    public record Report(
            @NotNull @Pattern(regexp = ID) String reportId,
            @NotNull @Pattern(regexp = ID) String cycleId,

            @NotNull @Pattern(regexp = "^[0-9]{4}-[0-9]{2}-[0-9]{2}$") String businessDate,

            @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency,
            @NotNull @Valid Rates rates,
            @NotNull @Min(1) Integer recordCount,
            @NotNull @Valid SignedMoney gross,
            @NotNull @Valid SignedMoney interchange,
            @NotNull @Valid Money schemeFees,
            @NotNull @Valid Money net,
            @NotNull @Pattern(regexp = "^(PAY|RECEIVE)$") String direction,
            @NotNull List<@NotNull @Valid Line> lines) {}

    public record Received(String reportId) {}

    @PostMapping("/network/v1/settlement-reports")
    public Received receive(@Valid @RequestBody Report r) {
        boolean oneCurrency = Stream.concat(
                        Stream.of(
                                r.gross().currency(),
                                r.interchange().currency(),
                                r.schemeFees().currency(),
                                r.net().currency()),
                        r.lines().stream()
                                .flatMap(l -> Stream.of(
                                        l.amount().currency(),
                                        l.interchange().currency(),
                                        l.schemeFee().currency())))
                .allMatch(c -> c.equals(r.currency()));
        if (!oneCurrency) {
            throw SettlementReportService.mixedCurrencies(r.reportId());
        }
        reports.receive(new SettlementReportService.Report(
                r.reportId(),
                r.cycleId(),
                r.businessDate(),
                r.currency(),
                r.rates().interchangeBps(),
                r.rates().schemeFeeBps(),
                r.recordCount(),
                r.gross().amountMinor(),
                r.interchange().amountMinor(),
                r.schemeFees().amountMinor(),
                r.net().amountMinor(),
                r.direction(),
                r.lines().stream()
                        .map(l -> new SettlementReportService.Line(
                                l.clearingId(),
                                l.amount().currency(),
                                l.amount().amountMinor(),
                                l.interchange().amountMinor(),
                                l.schemeFee().amountMinor(),
                                l.type() == null ? "SALE" : l.type(),
                                l.disputeId()))
                        .toList()));
        return new Received(r.reportId());
    }
}

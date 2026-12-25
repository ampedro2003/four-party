package dev.fourparty.network.routing;

import dev.fourparty.network.web.ApiTime;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** The operator API for an issuer's stand-in limits (contracts/network/v1/operator.yaml; ADR 0045). */
@RestController
public class StandInController {

    private static final String CODE = "^[a-z0-9][a-z0-9-]{1,31}$";

    private final StandInService standIn;

    public StandInController(StandInService standIn) {
        this.standIn = standIn;
    }

    public record StandInRequest(
            @NotNull @Pattern(regexp = "^[A-Z]{3}$") String currency,
            @NotNull @Min(1) @Max(100_000_000) Long maxAmountMinor,
            @NotNull @Min(1) @Max(100_000_000) Long dailyAmountMinor,
            @NotNull Boolean cardNotPresent) {}

    public record StandInResponse(
            String issuer,
            String currency,
            long maxAmountMinor,
            long dailyAmountMinor,
            boolean cardNotPresent,
            String updatedAt) {
        static StandInResponse from(String issuer, StandInRepository.Parameters p) {
            return new StandInResponse(
                    issuer,
                    p.currency(),
                    p.maxAmountMinor(),
                    p.dailyAmountMinor(),
                    p.cardNotPresent(),
                    ApiTime.format(p.updatedAt()));
        }
    }

    @PutMapping("/v1/members/{code}/stand-in")
    public StandInResponse put(
            @PathVariable @Pattern(regexp = CODE) String code, @Valid @RequestBody StandInRequest request) {
        return StandInResponse.from(
                code,
                standIn.put(
                        code,
                        new StandInService.Put(
                                request.currency(),
                                request.maxAmountMinor(),
                                request.dailyAmountMinor(),
                                request.cardNotPresent())));
    }

    @GetMapping("/v1/members/{code}/stand-in")
    public StandInResponse get(@PathVariable @Pattern(regexp = CODE) String code) {
        return StandInResponse.from(code, standIn.get(code));
    }

    @DeleteMapping("/v1/members/{code}/stand-in")
    public ResponseEntity<Void> delete(@PathVariable @Pattern(regexp = CODE) String code) {
        standIn.delete(code);
        return ResponseEntity.noContent().build();
    }
}

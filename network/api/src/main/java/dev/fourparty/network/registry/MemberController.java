package dev.fourparty.network.registry;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.network.web.ApiTime;
import dev.fourparty.network.web.PublicId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** The operator API (contracts/network/v1/operator.yaml; C1 design). */
@RestController
public class MemberController {

    static final String CODE = "^[a-z0-9][a-z0-9-]{1,31}$";
    static final String PREFIX = "^[0-9]{6,11}$";

    private final RegistryService registry;

    public MemberController(RegistryService registry) {
        this.registry = registry;
    }

    public record PutMemberRequest(
            @NotNull @Size(min = 1, max = 100) String name,

            @NotNull @Pattern(regexp = "^(ISSUER|ACQUIRER)$")
            String role,

            @Size(max = 2000) String endpoint,
            @Size(min = 16, max = 200) String outboundKey) {

        @Override
        public String toString() {
            return "PutMemberRequest[" + name + ", " + role + ", outboundKey <hidden>]";
        }
    }

    public record StatusRequest(
            @NotNull @Pattern(regexp = "^(ACTIVE|SUSPENDED)$")
            String status) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MemberResponse(
            String id,
            String code,
            String name,
            String role,
            String status,
            String endpoint,
            List<String> bins,
            String issuedKey,
            Boolean disputesEnabled,
            String createdAt) {

        static MemberResponse from(Member m, String issuedKey) {
            return new MemberResponse(
                    PublicId.encode(PublicId.MEMBER, m.id()),
                    m.code(),
                    m.name(),
                    m.role(),
                    m.status(),
                    m.endpoint(),
                    m.bins(),
                    issuedKey,
                    m.isIssuer() ? null : m.disputesEnabled(),
                    ApiTime.format(m.createdAt()));
        }

        @Override
        public String toString() {
            return "MemberResponse[" + code + ", issuedKey <hidden>]";
        }
    }

    public record BinResponse(String id, String prefix, String issuer, String createdAt) {
        static BinResponse from(BinRange b) {
            return new BinResponse(
                    PublicId.encode(PublicId.BIN, b.id()), b.prefix(), b.issuerCode(), ApiTime.format(b.createdAt()));
        }
    }

    public record RouteResponse(String issuer, String prefix) {}

    @GetMapping("/v1/members")
    public Map<String, List<MemberResponse>> list() {
        return Map.of(
                "data",
                registry.list().stream().map(m -> MemberResponse.from(m, null)).toList());
    }

    @PutMapping("/v1/members/{code}")
    public ResponseEntity<MemberResponse> put(
            @PathVariable @Pattern(regexp = CODE) String code, @Valid @RequestBody PutMemberRequest request) {
        RegistryService.PutResult result = registry.put(
                code,
                new RegistryService.PutMember(
                        request.name(), request.role(), request.endpoint(), request.outboundKey()));
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(MemberResponse.from(result.member(), result.issuedKey()));
    }

    @GetMapping("/v1/members/{code}")
    public MemberResponse get(@PathVariable @Pattern(regexp = CODE) String code) {
        return MemberResponse.from(registry.get(code), null);
    }

    @PatchMapping("/v1/members/{code}")
    public MemberResponse setStatus(
            @PathVariable @Pattern(regexp = CODE) String code, @Valid @RequestBody StatusRequest request) {
        return MemberResponse.from(registry.setStatus(code, request.status()), null);
    }

    @PutMapping("/v1/members/{code}/disputes")
    public MemberResponse enableDisputes(@PathVariable @Pattern(regexp = CODE) String code) {
        return MemberResponse.from(registry.setDisputesEnabled(code, true), null);
    }

    @org.springframework.web.bind.annotation.DeleteMapping("/v1/members/{code}/disputes")
    public MemberResponse disableDisputes(@PathVariable @Pattern(regexp = CODE) String code) {
        return MemberResponse.from(registry.setDisputesEnabled(code, false), null);
    }

    @PostMapping("/v1/members/{code}/key-rotations")
    public ResponseEntity<Map<String, String>> rotate(@PathVariable @Pattern(regexp = CODE) String code) {
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("issuedKey", registry.rotateKey(code)));
    }

    @PutMapping("/v1/members/{code}/bins/{prefix}")
    public ResponseEntity<BinResponse> putBin(
            @PathVariable @Pattern(regexp = CODE) String code, @PathVariable @Pattern(regexp = PREFIX) String prefix) {
        RegistryService.PutBinResult result = registry.putBin(code, prefix);
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(BinResponse.from(result.bin()));
    }

    @DeleteMapping("/v1/members/{code}/bins/{prefix}")
    public ResponseEntity<Void> deleteBin(
            @PathVariable @Pattern(regexp = CODE) String code, @PathVariable @Pattern(regexp = PREFIX) String prefix) {
        registry.deleteBin(code, prefix);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/v1/routes")
    public RouteResponse route(@RequestParam @Pattern(regexp = PREFIX) String bin) {
        BinRange range = registry.route(bin);
        return new RouteResponse(range.issuerCode(), range.prefix());
    }
}

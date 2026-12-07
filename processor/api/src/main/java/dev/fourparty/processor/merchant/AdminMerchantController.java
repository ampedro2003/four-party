package dev.fourparty.processor.merchant;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.fourparty.processor.web.ApiTime;
import dev.fourparty.processor.web.PublicId;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** The admin API (contracts/processor/v1/admin.yaml; PR1 design). */
@RestController
public class AdminMerchantController {

    static final String CODE = "^[a-z0-9][a-z0-9-]{1,31}$";
    static final String KEY_NAME = "^[a-z0-9][a-z0-9-]{0,31}$";

    private final MerchantService merchants;

    public AdminMerchantController(MerchantService merchants) {
        this.merchants = merchants;
    }

    public record PutMerchantRequest(
            @NotNull @Size(min = 1, max = 40) @Pattern(regexp = ".*\\S.*") String name,

            @NotNull @Pattern(regexp = "^[0-9]{4}$") String mcc,

            @NotNull @Size(min = 1, max = 40) @Pattern(regexp = ".*\\S.*") String city,

            @NotNull @Pattern(regexp = "^[A-Z]{2}$") String country) {}

    public record StatusRequest(
            @NotNull @Pattern(regexp = "^(ACTIVE|SUSPENDED)$")
            String status) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ApiKeyResponse(
            String id, String name, String prefix, String key, String createdAt, String lastUsedAt) {

        static ApiKeyResponse from(ApiKey k, String key) {
            return new ApiKeyResponse(
                    PublicId.encode(PublicId.API_KEY, k.id()),
                    k.name(),
                    k.prefix(),
                    key,
                    ApiTime.format(k.createdAt()),
                    k.lastUsedAt() == null ? null : ApiTime.format(k.lastUsedAt()));
        }

        @Override
        public String toString() {
            return "ApiKeyResponse[" + name + ", " + prefix + ", key <hidden>]";
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MerchantResponse(
            String id,
            String code,
            String name,
            String mcc,
            String city,
            String country,
            String status,
            List<ApiKeyResponse> apiKeys,
            String createdAt) {

        static MerchantResponse from(Merchant m, List<ApiKey> keys) {
            return new MerchantResponse(
                    PublicId.encode(PublicId.MERCHANT, m.id()),
                    m.code(),
                    m.name(),
                    m.mcc(),
                    m.city(),
                    m.country(),
                    m.status(),
                    keys == null
                            ? null
                            : keys.stream()
                                    .map(k -> ApiKeyResponse.from(k, null))
                                    .toList(),
                    ApiTime.format(m.createdAt()));
        }
    }

    @GetMapping("/admin/v1/merchants")
    public Map<String, List<MerchantResponse>> list() {
        return Map.of(
                "data",
                merchants.list().stream()
                        .map(m -> MerchantResponse.from(m, null))
                        .toList());
    }

    @PutMapping("/admin/v1/merchants/{code}")
    public ResponseEntity<MerchantResponse> put(
            @PathVariable @Pattern(regexp = CODE) String code, @Valid @RequestBody PutMerchantRequest request) {
        MerchantService.PutResult result = merchants.put(
                code,
                new MerchantService.PutMerchant(request.name(), request.mcc(), request.city(), request.country()));
        MerchantService.Details details = merchants.get(code);
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .body(MerchantResponse.from(details.merchant(), details.keys()));
    }

    @GetMapping("/admin/v1/merchants/{code}")
    public MerchantResponse get(@PathVariable @Pattern(regexp = CODE) String code) {
        MerchantService.Details details = merchants.get(code);
        return MerchantResponse.from(details.merchant(), details.keys());
    }

    @PatchMapping("/admin/v1/merchants/{code}")
    public MerchantResponse setStatus(
            @PathVariable @Pattern(regexp = CODE) String code, @Valid @RequestBody StatusRequest request) {
        MerchantService.Details details = merchants.setStatus(code, request.status());
        return MerchantResponse.from(details.merchant(), details.keys());
    }

    @PutMapping("/admin/v1/merchants/{code}/api-keys/{name}")
    public ResponseEntity<ApiKeyResponse> putKey(
            @PathVariable @Pattern(regexp = CODE) String code, @PathVariable @Pattern(regexp = KEY_NAME) String name) {
        MerchantService.PutKeyResult result = merchants.putKey(code, name);
        return ResponseEntity.status(result.key() != null ? HttpStatus.CREATED : HttpStatus.OK)
                .header("Cache-Control", "no-store")
                .body(ApiKeyResponse.from(result.apiKey(), result.key()));
    }

    @DeleteMapping("/admin/v1/merchants/{code}/api-keys/{name}")
    public ResponseEntity<Void> revokeKey(
            @PathVariable @Pattern(regexp = CODE) String code, @PathVariable @Pattern(regexp = KEY_NAME) String name) {
        merchants.revokeKey(code, name);
        return ResponseEntity.noContent().build();
    }
}

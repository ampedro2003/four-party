package dev.fourparty.processor.merchant;

import dev.fourparty.processor.web.PublicId;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The merchant API's "who am I" (contracts/processor/v1/payments.yaml; PR1 design). */
@RestController
public class MerchantController {

    public record MerchantResponse(String id, String code, String name, String mcc, String city, String country) {}

    @GetMapping("/v1/merchant")
    public MerchantResponse me(HttpServletRequest request) {
        Merchant m = MerchantKeyFilter.merchant(request);
        return new MerchantResponse(
                PublicId.encode(PublicId.MERCHANT, m.id()), m.code(), m.name(), m.mcc(), m.city(), m.country());
    }
}

package dev.fourparty.network.contract;

import com.atlassian.oai.validator.OpenApiInteractionValidator;
import com.atlassian.oai.validator.model.Request;
import com.atlassian.oai.validator.model.SimpleResponse;
import com.atlassian.oai.validator.report.ValidationReport;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Checks real HTTP responses against an OpenAPI 3.1 spec, so the network's code can't silently drift
 * from {@code contracts/network/v1/*.yaml} (ADR 0012, conventions "How specs are checked").
 *
 * <p>Integration tests send a real request to the running app, then call {@link #assertMatches}: the
 * status code must be documented for that operation, the content type must be one the spec allows,
 * and the body must match the schema (required fields, types, enums, formats, no extra properties
 * where the schema forbids them).
 *
 * <p>The spec is loaded from its file on disk, not from the classpath, so relative {@code $ref}s to
 * {@code contracts/common/v1/common.yaml} resolve exactly as they do for the contract linter.
 */
public final class OpenApiContract {

    /** The operator API, relative to {@code network/api/} (Maven's working directory). */
    public static final Path OPERATOR_V1 = Path.of("../../contracts/network/v1/operator.yaml");

    private final OpenApiInteractionValidator validator;

    private OpenApiContract(OpenApiInteractionValidator validator) {
        this.validator = validator;
    }

    /** The operator API's published contract. */
    public static OpenApiContract operator() {
        return load(OPERATOR_V1);
    }

    /** Loads a spec from a file. Fails if the file is missing or is not a valid OpenAPI document. */
    public static OpenApiContract load(Path spec) {
        Path file = spec.toAbsolutePath().normalize();
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("OpenAPI spec not found: " + file);
        }
        return new OpenApiContract(OpenApiInteractionValidator.createForSpecificationUrl(
                        file.toUri().toString())
                .build());
    }

    /** Fails the test, listing every mismatch, if the response doesn't match the spec. */
    public void assertMatches(HttpResponse<String> response) {
        List<String> problems = check(response);
        if (!problems.isEmpty()) {
            throw new AssertionError("Response to " + response.request().method() + " "
                    + response.request().uri().getPath() + " does not match the OpenAPI spec:\n  - "
                    + String.join("\n  - ", problems));
        }
    }

    /** Every mismatch between a real response and the spec; empty if it matches. */
    public List<String> check(HttpResponse<String> response) {
        SimpleResponse.Builder builder =
                SimpleResponse.Builder.status(response.statusCode()).withBody(response.body());
        for (Map.Entry<String, List<String>> header : response.headers().map().entrySet()) {
            builder.withHeader(header.getKey(), header.getValue());
        }
        Request.Method method =
                Request.Method.valueOf(response.request().method().toUpperCase(Locale.ROOT));
        return check(method, response.request().uri().getPath(), builder.build());
    }

    /**
     * Fails if a request body the network sent (to a fake member) doesn't match the spec: used for the
     * issuer interface, where the network is the client (C3 review).
     */
    public void assertRequestMatches(String path, String body) {
        com.atlassian.oai.validator.model.SimpleRequest request =
                com.atlassian.oai.validator.model.SimpleRequest.Builder.post(path)
                        .withContentType("application/json")
                        .withBody(body)
                        .build();
        List<String> problems = validator.validateRequest(request).getMessages().stream()
                .filter(message -> message.getLevel() == ValidationReport.Level.ERROR)
                .map(message -> message.getKey() + ": " + message.getMessage())
                .toList();
        if (!problems.isEmpty()) {
            throw new AssertionError(
                    "Request to " + path + " does not match the OpenAPI spec:\n  - " + String.join("\n  - ", problems));
        }
    }

    /** Every mismatch between a response and the spec; empty if it matches. */
    public List<String> check(Request.Method method, String path, SimpleResponse response) {
        ValidationReport report = validator.validateResponse(path, method, response);
        return report.getMessages().stream()
                .filter(message -> message.getLevel() == ValidationReport.Level.ERROR)
                .map(message -> message.getKey() + ": " + message.getMessage())
                .toList();
    }
}

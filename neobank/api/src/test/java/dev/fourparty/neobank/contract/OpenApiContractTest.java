package dev.fourparty.neobank.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.atlassian.oai.validator.model.Request;
import com.atlassian.oai.validator.model.SimpleResponse;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Proves the contract check catches what it should, before any real endpoint depends on it (ADR 0012).
 * Like the contract linter's fixtures, each test feeds a deliberately wrong response and expects a
 * failure. The fixture spec uses OpenAPI 3.1-only keywords and the shared common schemas, so these
 * tests also prove 3.1 support and cross-file {@code $ref} resolution.
 */
class OpenApiContractTest {

    private static final OpenApiContract FIXTURE =
            OpenApiContract.load(Path.of("src/test/resources/contract-fixture/openapi.yaml"));

    private static final String PATH = "/v1/things/thg_01JDQ7ZK3M8X4VYB2N6T9RCWHF";

    private static final String VALID_THING = """
            {
              "object": "THING",
              "id": "thg_01JDQ7ZK3M8X4VYB2N6T9RCWHF",
              "balance": { "amountMinor": 2347, "currency": "EUR" },
              "nickname": null
            }
            """;

    @Test
    void neobankSpecLoads() {
        OpenApiContract neobank = OpenApiContract.neobank();

        assertThat(neobank).isNotNull();
    }

    @Test
    void missingSpecFileFailsLoudly() {
        assertThatThrownBy(() -> OpenApiContract.load(Path.of("does-not-exist.yaml")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("OpenAPI spec not found");
    }

    @Test
    void acceptsAResponseThatMatchesTheSpec() {
        assertThat(check(200, "application/json", VALID_THING)).isEmpty();
    }

    @Test
    void rejectsAFloatingPointAmount() {
        String body = VALID_THING.replace("2347", "23.47");

        assertRejected(check(200, "application/json", body), "validation.response.body.schema.type");
    }

    @Test
    void rejectsAMissingRequiredField() {
        String body = """
                { "object": "THING", "id": "thg_01JDQ7ZK3M8X4VYB2N6T9RCWHF" }
                """;

        assertRejected(check(200, "application/json", body), "validation.response.body.schema.required");
    }

    @Test
    void rejectsAnExtraPropertyWhereTheSchemaForbidsIt() {
        // Money in common.yaml has additionalProperties: false.
        String body = VALID_THING.replace("\"currency\": \"EUR\"", "\"currency\": \"EUR\", \"rate\": \"1.0\"");

        assertRejected(check(200, "application/json", body), "validation.response.body.schema.additionalProperties");
    }

    @Test
    void rejectsAMalformedId() {
        String body = VALID_THING.replace("\"thg_01JDQ7ZK3M8X4VYB2N6T9RCWHF\"", "\"12345\"");

        assertRejected(check(200, "application/json", body), "validation.response.body.schema.pattern");
    }

    @Test
    void enforcesConstWhichOnlyExistsInOpenApi31() {
        String body = VALID_THING.replace("\"THING\"", "\"OTHER\"");

        assertRejected(check(200, "application/json", body), "validation.response.body.schema.const");
    }

    @Test
    void enforcesTypeArraysWhichOnlyExistInOpenApi31() {
        String body = VALID_THING.replace("\"nickname\": null", "\"nickname\": 42");

        assertRejected(check(200, "application/json", body), "validation.response.body.schema.type");
    }

    @Test
    void rejectsAnUndocumentedStatusCode() {
        String problem = """
                { "type": "about:blank", "title": "Oops", "status": 500, "code": "INTERNAL" }
                """;

        assertRejected(check(500, "application/problem+json", problem), "validation.response.status.unknown");
    }

    @Test
    void acceptsAProblemThatMatchesTheSpec() {
        // The positive twin of the next two tests: proves they fail for the reason they claim, not
        // because the shared Problem response can't be resolved at all.
        String problem = """
                { "type": "about:blank", "title": "Not found", "status": 404, "code": "NOT_FOUND" }
                """;

        assertThat(check(404, "application/problem+json", problem)).isEmpty();
    }

    @Test
    void rejectsAnErrorThatIsNotProblemJson() {
        String problem = """
                { "type": "about:blank", "title": "Not found", "status": 404, "code": "NOT_FOUND" }
                """;

        assertRejected(check(404, "application/json", problem), "validation.response.contentType.notAllowed");
    }

    @Test
    void rejectsAProblemWithoutItsCode() {
        // Problem in common.yaml requires a stable machine-readable code (conventions §5).
        String problem = """
                { "type": "about:blank", "title": "Not found", "status": 404 }
                """;

        assertRejected(check(404, "application/problem+json", problem), "validation.response.body.schema.required");
    }

    /** Asserts the response was rejected, and for the expected reason (the validator's message key). */
    private static void assertRejected(List<String> problems, String expectedKey) {
        assertThat(problems).anySatisfy(problem -> assertThat(problem).startsWith(expectedKey + ":"));
    }

    private static List<String> check(int status, String contentType, String body) {
        SimpleResponse response = SimpleResponse.Builder.status(status)
                .withContentType(contentType)
                .withBody(body)
                .build();
        return FIXTURE.check(Request.Method.GET, PATH, response);
    }
}

package com.paymentledger.version;

import static com.fasterxml.jackson.databind.node.JsonNodeType.NULL;
import static com.fasterxml.jackson.databind.node.JsonNodeType.NUMBER;
import static com.fasterxml.jackson.databind.node.JsonNodeType.OBJECT;
import static com.fasterxml.jackson.databind.node.JsonNodeType.STRING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.StreamSupport;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeType;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.paymentledger.LedgerFixtures;

/**
 * The public contract of API version 2026-12-10, and the policy for changing it:
 *
 * <ul>
 * <li>Adding an optional field is <b>not breaking</b>. It needs no new version.</li>
 * <li>Removing or renaming a field, or changing its type, is <b>breaking</b>. It fails this class on
 * purpose: ship it under a new version date and keep serving the old shape to clients pinned to
 * earlier ones. Do not just edit the contract below to make the test pass.</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
class ApiContractTest {

    private static final String VERSION = "2026-12-10";

    // Field (as a JSON pointer) to the types it may have. Fields not listed here are allowed.
    private static final Map<String, Set<JsonNodeType>> CHARGE = contract(
            "/id", STRING, "/status", STRING, "/amount", NUMBER, "/currency", STRING, "/metadata", OBJECT);

    private static final Map<String, Set<JsonNodeType>> BALANCE = contract(
            "/account_id", STRING, "/balance", NUMBER, "/currency", STRING);

    private static final Map<String, Set<JsonNodeType>> ERROR = contract("/error", STRING);

    private static final Map<String, Set<JsonNodeType>> WEBHOOK_EVENT = contract(
            "/id", STRING, "/type", STRING, "/status", STRING, "/attempts", NUMBER, "/created_at", STRING,
            "/payload/id", STRING, "/payload/type", STRING, "/payload/created_at", STRING,
            "/payload/data/id", STRING, "/payload/data/status", STRING, "/payload/data/amount", NUMBER,
            "/payload/data/currency", STRING, "/payload/data/source_account", STRING,
            "/payload/data/destination_account", STRING, "/payload/data/metadata", OBJECT);

    static {
        WEBHOOK_EVENT.put("/next_retry_at", Set.of(STRING, NULL));
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ObjectMapper json;

    private String source;
    private String destination;

    @BeforeEach
    void accounts() {
        source = "acc_" + LedgerFixtures.account(jdbc, "CUSTOMER");
        destination = "acc_" + LedgerFixtures.account(jdbc, "MERCHANT");
    }

    @Test
    void theChargeResponseHonoursTheContract() throws Exception {
        JsonNode charge = call(charge(request()), 201);

        assertThat(violations(charge, CHARGE)).isEmpty();
        assertThat(charge.get("id").asText()).startsWith("txn_");
        assertThat(charge.get("status").asText()).isEqualTo("succeeded");
    }

    @Test
    void theBalanceAndErrorResponsesHonourTheContract() throws Exception {
        assertThat(violations(call(get("/v1/accounts/" + destination + "/balance"), 200), BALANCE)).isEmpty();
        assertThat(violations(call(get("/v1/accounts/acc_" + UUID.randomUUID() + "/balance"), 404), ERROR))
                .isEmpty();
    }

    @Test
    void theWebhookEventAndItsPayloadHonourTheContract() throws Exception {
        String chargeId = call(charge(request()), 201).get("id").asText();

        JsonNode list = call(get("/v1/webhook-events"), 200);

        JsonNode event = StreamSupport.stream(list.get("data").spliterator(), false)
                .filter(item -> item.at("/payload/data/id").asText().equals(chargeId))
                .findFirst()
                .orElseThrow();
        assertThat(violations(event, WEBHOOK_EVENT)).isEmpty();
        assertThat(event.at("/payload/type").asText()).isEqualTo("charge.succeeded");
    }

    /** Requests are a contract too: what worked yesterday must keep working. */
    @Test
    void aRequestWithOnlyTheRequiredFieldsIsStillAccepted() throws Exception {
        ObjectNode request = request();
        request.remove("metadata");

        call(charge(request), 201);
    }

    @Test
    void addingAnOptionalFieldIsNotBreaking() throws Exception {
        ObjectNode request = request().put("description", "a field this version does not know");
        ObjectNode response = (ObjectNode) call(charge(request), 201);

        response.put("description", "a field added later");

        assertThat(violations(response, CHARGE)).isEmpty();
    }

    @Test
    void removingAResponseFieldIsBreaking() throws Exception {
        ObjectNode response = (ObjectNode) call(charge(request()), 201);

        response.remove("currency");

        assertThat(violations(response, CHARGE)).containsExactly("/currency is missing");
    }

    @Test
    void renamingAResponseFieldIsBreaking() throws Exception {
        ObjectNode response = (ObjectNode) call(charge(request()), 201);

        response.set("total", response.remove("amount"));

        assertThat(violations(response, CHARGE)).containsExactly("/amount is missing");
    }

    @Test
    void changingAFieldsTypeIsBreaking() throws Exception {
        ObjectNode response = (ObjectNode) call(charge(request()), 201);

        response.put("amount", "10");

        assertThat(violations(response, CHARGE)).containsExactly("/amount is now STRING");
    }

    @Test
    void renamingARequestFieldIsBreaking() throws Exception {
        ObjectNode request = request();
        request.set("source", request.remove("source_account"));

        assertThat(violations(call(charge(request), 400), ERROR)).isEmpty();
    }

    private ObjectNode request() {
        ObjectNode request = json.createObjectNode()
                .put("amount", 10)
                .put("currency", "inr")
                .put("source_account", source)
                .put("destination_account", destination);
        request.putObject("metadata").put("order_id", "ord_789");
        return request;
    }

    private MockHttpServletRequestBuilder charge(JsonNode body) {
        return post("/v1/charges")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body.toString());
    }

    private JsonNode call(MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        var response = mvc.perform(request.header("Stripe-Version", VERSION)).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(expectedStatus);
        return json.readTree(response.getContentAsByteArray());
    }

    private static List<String> violations(JsonNode response, Map<String, Set<JsonNodeType>> contract) {
        List<String> violations = new ArrayList<>();
        contract.forEach((field, types) -> {
            JsonNode value = response.at(field);
            if (value.isMissingNode()) {
                violations.add(field + " is missing");
            } else if (!types.contains(value.getNodeType())) {
                violations.add(field + " is now " + value.getNodeType());
            }
        });
        return violations;
    }

    private static Map<String, Set<JsonNodeType>> contract(Object... fieldsAndTypes) {
        Map<String, Set<JsonNodeType>> contract = new LinkedHashMap<>();
        for (int i = 0; i < fieldsAndTypes.length; i += 2) {
            contract.put((String) fieldsAndTypes[i], Set.of((JsonNodeType) fieldsAndTypes[i + 1]));
        }
        return contract;
    }
}

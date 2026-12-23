package com.bxtralabs.pod.processor.service.handlers.razorpay;

import com.bxtralabs.pod.processor.model.graph.GraphNode;
import com.bxtralabs.pod.processor.service.handlers.AccountRejectedException;
import com.bxtralabs.pod.processor.service.handlers.PermanentStepException;
import com.bxtralabs.pod.processor.service.handlers.StepContext;
import com.bxtralabs.pod.processor.service.handlers.StepCredentials;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RazorpayHandlerTest {

    private final JsonMapper json = JsonMapper.builder().build();
    private HttpServer server;
    private RazorpayHandler handler;
    private String base;
    // "METHOD path?query" per call, in order, and each call's JSON body and Authorization.
    private final List<String> calls = new ArrayList<>();
    private final List<Map<?, ?>> bodies = new ArrayList<>();
    private final List<String> auths = new ArrayList<>();
    private final List<String> idempotency = new ArrayList<>();
    // "METHOD path" -> "status:body"
    private final Map<String, String> answers = new HashMap<>();

    private static final StepCredentials KEY = new StepCredentials("con_1", "app_razorpay", "TOKEN",
            Map.of("keyId", "rzp_test_AbCd1234", "keySecret", "shh"));
    private static final StepContext RUN = new StepContext("stp_01jabc", 1, 0, false);
    private static final String LINK = "{\"id\":\"plink_1\",\"short_url\":\"https://rzp.io/i/abc\",\"status\":\"created\","
            + "\"amount\":50000,\"currency\":\"INR\",\"reference_id\":\"stp_01jabc\",\"description\":\"Order 42\",\"expire_by\":0}";
    // Razorpay's real answer, from test mode.
    private static final String TAKEN = "400:{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"payment link with given "
            + "reference_id: stp_01jabc already exists. Please create a payment link with a different reference_id\",\"metadata\":[]}}";

    @BeforeEach
    void start() throws IOException {
        answers.put("POST /payment_links", "200:" + LINK);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String key = ex.getRequestMethod() + " " + ex.getRequestURI().getPath();
            String query = ex.getRequestURI().getRawQuery();
            calls.add(key + (query == null ? "" : "?" + query));
            bodies.add(body.isEmpty() ? Map.of() : json.readValue(body, Map.class));
            auths.add(ex.getRequestHeaders().getFirst("Authorization"));
            idempotency.add(ex.getRequestHeaders().getFirst("X-Refund-Idempotency"));
            String answer = answers.getOrDefault(key, "404:{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"The requested URL was not found on the server.\"}}");
            respond(ex, Integer.parseInt(answer.substring(0, 3)), answer.substring(4));
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        handler = new RazorpayHandler(json, base, 0);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static GraphNode node() {
        return new GraphNode("a", "action", "Razorpay", "item", "Step", RazorpayHandler.CREATE_PAYMENT_LINK, Map.of(), null,
                "app_razorpay", "con_1", null);
    }

    private Map<String, Object> create(Map<String, Object> input) throws Exception {
        return handler.execute(node(), input, KEY, RUN);
    }

    private String createFails(Map<String, Object> input) {
        return assertThrows(PermanentStepException.class, () -> create(input)).getMessage();
    }

    private static String list(String... links) {
        return "200:{\"entity\":\"collection\",\"count\":" + links.length + ",\"payment_links\":[" + String.join(",", links) + "]}";
    }

    @Test
    void createsALinkWithTheStepRunAsItsReference() throws Exception {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("amount", 50000);
        input.put("currency", "inr");
        input.put("description", "Order 42");
        input.put("customerName", "Ada");
        input.put("customerEmail", "ada@example.com");
        input.put("notify", "email");
        input.put("notes", Map.of("order", "42"));
        Map<String, Object> out = create(input);

        assertEquals(List.of("POST /payment_links"), calls);
        assertEquals("Basic " + Base64.getEncoder().encodeToString("rzp_test_AbCd1234:shh".getBytes(StandardCharsets.UTF_8)), auths.get(0));
        Map<?, ?> sent = bodies.get(0);
        assertEquals(50000, sent.get("amount"));
        assertEquals("INR", sent.get("currency"));
        assertEquals("stp_01jabc", sent.get("reference_id"));
        assertEquals(Map.of("name", "Ada", "email", "ada@example.com"), sent.get("customer"));
        assertEquals(Map.of("email", true, "sms", false), sent.get("notify"));
        assertEquals(Map.of("order", "42", "autom8r_step", "stp_01jabc"), sent.get("notes"));
        assertNull(sent.get("expire_by"));

        assertEquals("plink_1", out.get("id"));
        assertEquals("https://rzp.io/i/abc", out.get("shortUrl"));
        assertEquals("created", out.get("status"));
        assertNull(out.get("expireBy"), "Razorpay sends 0 when unset");
    }

    @Test
    void theUsersOwnReferenceAndAnExpiryAreSent() throws Exception {
        long before = System.currentTimeMillis() / 1000;
        create(Map.of("amount", "1500", "referenceId", "INV-42", "expiresInDays", 7));
        Map<?, ?> sent = bodies.get(0);
        assertEquals("INV-42", sent.get("reference_id"));
        assertEquals("INR", sent.get("currency"), "the default");
        long expires = ((Number) sent.get("expire_by")).longValue();
        assertTrue(expires >= before + 7 * 86400 && expires <= before + 7 * 86400 + 5);
        assertEquals(Map.of("autom8r_step", "stp_01jabc"), sent.get("notes"), "still names the step run");
        assertNull(sent.get("customer"));
    }

    @Test
    void aRetryOfALinkThatWasCreatedReturnsItInsteadOfMakingAnother() throws Exception {
        answers.put("POST /payment_links", TAKEN);
        String ours = LINK.replace("\"expire_by\":0", "\"expire_by\":0,\"notes\":{\"autom8r_step\":\"stp_01jabc\"}");
        answers.put("GET /payment_links", list(ours));

        Map<String, Object> out = create(Map.of("amount", 50000));
        assertEquals(List.of("POST /payment_links", "GET /payment_links?reference_id=stp_01jabc"), calls);
        assertEquals("plink_1", out.get("id"));
        assertEquals("https://rzp.io/i/abc", out.get("shortUrl"));
    }

    @Test
    void someoneElsesLinkWithTheReferenceFailsTheStep() {
        answers.put("POST /payment_links", TAKEN);
        String theirs = LINK.replace("stp_01jabc", "INV-42").replace("\"expire_by\":0", "\"expire_by\":0,\"notes\":{\"autom8r_step\":\"stp_older\"}");
        answers.put("GET /payment_links", list(theirs));

        String message = createFails(Map.of("amount", 50000, "referenceId", "INV-42"));
        assertTrue(message.contains("reference INV-42 already exists (plink_1)"), message);
        assertEquals("GET /payment_links?reference_id=INV-42", calls.get(1));

        // A link made outside Autom8r has no note at all.
        answers.put("GET /payment_links", list(LINK.replace("stp_01jabc", "INV-42").replace("\"expire_by\":0", "\"expire_by\":0,\"notes\":[]")));
        assertTrue(createFails(Map.of("amount", 50000, "referenceId", "INV-42")).contains("already exists"));
    }

    @Test
    void aTakenReferenceNotListedYetIsTriedAgainLater() {
        answers.put("POST /payment_links", TAKEN);
        answers.put("GET /payment_links", list());
        Exception e = assertThrows(IllegalStateException.class, () -> create(Map.of("amount", 50000)));
        assertTrue(e.getMessage().contains("will try again"));
    }

    @Test
    void razorpayProblemsAreRetriedAndKeysItRejectsMarkTheAccount() {
        answers.put("POST /payment_links", "503:{}");
        assertThrows(IllegalStateException.class, () -> create(Map.of("amount", 50000)), "5xx: retrying is safe");
        answers.put("POST /payment_links", "429:{\"error\":{\"description\":\"Too many requests\"}}");
        assertThrows(IllegalStateException.class, () -> create(Map.of("amount", 50000)));

        answers.put("POST /payment_links", "401:{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"Authentication failed\"}}");
        assertThrows(AccountRejectedException.class, () -> create(Map.of("amount", 50000)));
        answers.put("POST /payment_links", "400:{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"The api key provided is invalid\"}}");
        assertThrows(AccountRejectedException.class, () -> create(Map.of("amount", 50000)));

        answers.put("POST /payment_links", "400:{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"contact: the length must be between 8 and 14.\"}}");
        assertTrue(createFails(Map.of("amount", 50000, "customerContact", "12")).contains("contact: the length must be between 8 and 14"));
        answers.put("POST /payment_links", "400:{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"reference_id: the length must be no more than 40.\"}}");
        assertTrue(createFails(Map.of("amount", 50000)).contains("no more than 40"), "a length error isn't a taken reference");
        assertFalse(calls.contains("GET /payment_links?reference_id=stp_01jabc"));
    }

    @Test
    void badSettingsFailBeforeCallingRazorpay() {
        assertTrue(createFails(Map.of()).contains("Amount must be a whole number"));
        assertTrue(createFails(Map.of("amount", "12.5")).contains("in paise"));
        assertTrue(createFails(Map.of("amount", 50)).contains("at least 100 paise"));
        assertTrue(createFails(Map.of("amount", 0, "currency", "USD")).contains("more than 0"));
        assertTrue(createFails(Map.of("amount", 500, "currency", "rupees")).contains("three-letter"));
        assertTrue(createFails(Map.of("amount", 500, "referenceId", "x".repeat(41))).contains("at most 40"));
        assertTrue(createFails(Map.of("amount", 500, "notify", "email")).contains("customer's email"));
        assertTrue(createFails(Map.of("amount", 500, "notify", "sms")).contains("customer's phone"));
        assertTrue(createFails(Map.of("amount", 500, "notify", "pigeon")).contains("none, email, sms or both"));
        assertTrue(createFails(Map.of("amount", 500, "customerEmail", "nope")).contains("isn't an email"));
        assertTrue(createFails(Map.of("amount", 500, "expiresInDays", 200)).contains("at most 180 days"));
        Map<String, Object> many = new HashMap<>();
        for (int i = 0; i < 15; i++) many.put("k" + i, "v");
        assertTrue(createFails(Map.of("amount", 500, "notes", many)).contains("at most 14 notes"));
        assertTrue(calls.isEmpty());

        assertTrue(assertThrows(PermanentStepException.class, () -> handler.execute(node(), Map.of("amount", 500), null, RUN))
                .getMessage().contains("needs a Razorpay account"));
    }

    // ---- refunds ----

    private static final String REFUND = "{\"id\":\"rfnd_1\",\"entity\":\"refund\",\"amount\":50000,\"currency\":\"INR\","
            + "\"payment_id\":\"pay_9\",\"receipt\":\"stp_01jabc\",\"status\":\"processed\",\"speed_processed\":\"normal\","
            + "\"created_at\":1700000000}";

    private Map<String, Object> refund(Map<String, Object> input) throws Exception {
        GraphNode node = new GraphNode("a", "action", "Razorpay", "item", "Step", RazorpayHandler.REFUND_PAYMENT, Map.of(), null,
                "app_razorpay", "con_1", null);
        return handler.execute(node, input, KEY, RUN);
    }

    private String refundFails(Map<String, Object> input) {
        return assertThrows(PermanentStepException.class, () -> refund(input)).getMessage();
    }

    private static String refundError(int status, String description) {
        return status + ":{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"" + description + "\"}}";
    }

    @Test
    void aRefundCarriesTheStepRunAsItsIdempotencyKeyAndReceipt() throws Exception {
        answers.put("POST /payments/pay_9/refund", "200:" + REFUND);
        Map<String, Object> out = refund(Map.of("paymentId", "pay_9", "amount", 50000, "speed", "optimum", "notes", Map.of("why", "late")));

        assertEquals(List.of("POST /payments/pay_9/refund"), calls);
        assertEquals("stp_01jabc", idempotency.get(0));
        assertEquals(Map.of("amount", 50000, "speed", "optimum", "receipt", "stp_01jabc", "notes", Map.of("why", "late")), bodies.get(0));
        assertEquals("rfnd_1", out.get("id"));
        assertEquals("processed", out.get("status"));
        assertEquals("pay_9", out.get("paymentId"));
        assertEquals("normal", out.get("speed"));
        assertEquals("2023-11-14T22:13:20Z", out.get("createdAt"));
    }

    @Test
    void noAmountRefundsAllOfIt() throws Exception {
        answers.put("POST /payments/pay_9/refund", "200:" + REFUND);
        refund(Map.of("paymentId", "pay_9"));
        assertEquals(Map.of("speed", "normal", "receipt", "stp_01jabc"), bodies.get(0));
    }

    @Test
    void aRefundAnEarlierAttemptMadeIsReturnedNotRepeated() throws Exception {
        answers.put("GET /payments/pay_9/refunds", "200:{\"entity\":\"collection\",\"count\":2,\"items\":["
                + REFUND.replace("rfnd_1", "rfnd_0").replace("stp_01jabc", "stp_someone_else") + "," + REFUND + "]}");
        for (String refused : List.of("Duplicate receipt found for this refund request.", "The payment has been fully refunded already.",
                "The refund amount provided is greater than amount captured.")) {
            calls.clear();
            answers.put("POST /payments/pay_9/refund", refundError(400, refused));
            assertEquals("rfnd_1", refund(Map.of("paymentId", "pay_9")).get("id"), refused);
            assertEquals(List.of("POST /payments/pay_9/refund", "GET /payments/pay_9/refunds?count=100"), calls);
        }
    }

    @Test
    void aPaymentSomeoneElseRefundedFailsWithRazorpaysReason() {
        answers.put("GET /payments/pay_9/refunds", "200:{\"entity\":\"collection\",\"count\":1,\"items\":["
                + REFUND.replace("stp_01jabc", "stp_someone_else") + "]}");
        answers.put("POST /payments/pay_9/refund", refundError(400, "The payment has been fully refunded already."));
        assertTrue(refundFails(Map.of("paymentId", "pay_9")).contains("fully refunded already"));

        answers.put("POST /payments/pay_9/refund", refundError(400, "Duplicate receipt found for this refund request."));
        assertThrows(IllegalStateException.class, () -> refund(Map.of("paymentId", "pay_9")),
                "ours, by its receipt, but not listed yet");
    }

    @Test
    void refundProblemsRazorpayNamesAreRetriedOrFailTheStep() {
        answers.put("POST /payments/pay_9/refund", refundError(409, "Another request with the same idempotency key is still in progress."));
        assertThrows(IllegalStateException.class, () -> refund(Map.of("paymentId", "pay_9")));
        answers.put("POST /payments/pay_9/refund", refundError(409, "Different request with the same idempotency key has already been processed."));
        assertTrue(refundFails(Map.of("paymentId", "pay_9")).contains("different settings"));
        answers.put("POST /payments/pay_9/refund", "502:{}");
        assertThrows(IllegalStateException.class, () -> refund(Map.of("paymentId", "pay_9")), "safe to retry: the key");

        answers.put("POST /payments/pay_9/refund", refundError(400, "The payment status should be captured for action to be taken."));
        assertTrue(refundFails(Map.of("paymentId", "pay_9")).contains("should be captured"));
        answers.put("POST /payments/pay_9/refund", refundError(400, "Your account does not have enough balance to carry out the refund operation."));
        assertTrue(refundFails(Map.of("paymentId", "pay_9")).contains("enough balance"));
        answers.put("POST /payments/pay_9/refund", "404:{\"message\":\"no Route matched with those values\"}");
        assertTrue(refundFails(Map.of("paymentId", "pay_9")).contains("couldn't find payment pay_9"));
        answers.put("POST /payments/pay_9/refund", refundError(401, "Authentication failed"));
        assertThrows(AccountRejectedException.class, () -> refund(Map.of("paymentId", "pay_9")));
        assertFalse(calls.stream().anyMatch(c -> c.startsWith("GET")), "nothing here looks for an earlier refund");
    }

    @Test
    void badRefundSettingsFailBeforeCallingRazorpay() {
        assertTrue(refundFails(Map.of()).contains("Set Payment ID"));
        assertTrue(refundFails(Map.of("paymentId", "ch_1")).contains("isn't a Razorpay payment ID"));
        assertTrue(refundFails(Map.of("paymentId", "pay_9", "amount", "1.5")).contains("whole number"));
        assertTrue(refundFails(Map.of("paymentId", "pay_9", "amount", 0)).contains("more than 0"));
        assertTrue(refundFails(Map.of("paymentId", "pay_9", "speed", "warp")).contains("normal or optimum"));
        Map<String, Object> many = new HashMap<>();
        for (int i = 0; i < 16; i++) many.put("k" + i, "v");
        assertTrue(refundFails(Map.of("paymentId", "pay_9", "notes", many)).contains("at most 15 notes"));
        assertTrue(calls.isEmpty());
    }

    // ---- payments, links, customers, orders ----

    private Map<String, Object> run(String type, Map<String, Object> input, StepContext context) throws Exception {
        GraphNode node = new GraphNode("a", "action", "Razorpay", "item", "Step", type, Map.of(), null, "app_razorpay", "con_1", null);
        return handler.execute(node, input, KEY, context);
    }

    private static final String PAYMENT = "{\"id\":\"pay_9\",\"entity\":\"payment\",\"amount\":50000,\"currency\":\"INR\","
            + "\"status\":\"captured\",\"method\":\"upi\",\"captured\":true,\"amount_refunded\":0,\"refund_status\":null,"
            + "\"email\":\"ada@example.com\",\"contact\":\"+919999999999\",\"order_id\":\"order_1\",\"notes\":[],\"fee\":1180,"
            + "\"tax\":180,\"error_description\":null,\"created_at\":1700000000}";

    @Test
    void getPaymentReturnsItsDetails() throws Exception {
        answers.put("GET /payments/pay_9", "200:" + PAYMENT);
        Map<String, Object> out = run(RazorpayHandler.FETCH_PAYMENT, Map.of("paymentId", "pay_9"), RUN);
        assertEquals(List.of("GET /payments/pay_9"), calls);
        assertEquals("captured", out.get("status"));
        assertEquals("upi", out.get("method"));
        assertEquals(true, out.get("captured"));
        assertEquals(Map.of(), out.get("notes"));
        assertEquals("2023-11-14T22:13:20Z", out.get("createdAt"));

        answers.put("GET /payments/pay_9", "400:{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"The id provided does not exist\"}}");
        assertTrue(assertThrows(PermanentStepException.class, () -> run(RazorpayHandler.FETCH_PAYMENT, Map.of("paymentId", "pay_9"), RUN))
                .getMessage().contains("does not exist"));
        assertThrows(PermanentStepException.class, () -> run(RazorpayHandler.FETCH_PAYMENT, Map.of("paymentId", "order_1"), RUN));
    }

    @Test
    void captureTakesTheWholePaymentUnlessToldAndLeavesACapturedOneAlone() throws Exception {
        answers.put("GET /payments/pay_9", "200:" + PAYMENT.replace("\"captured\",", "\"authorized\",").replace("true", "false"));
        answers.put("POST /payments/pay_9/capture", "200:" + PAYMENT);
        assertEquals("captured", run(RazorpayHandler.CAPTURE_PAYMENT, Map.of("paymentId", "pay_9"), RUN).get("status"));
        assertEquals(List.of("GET /payments/pay_9", "POST /payments/pay_9/capture"), calls);
        assertEquals(Map.of("amount", 50000, "currency", "INR"), bodies.get(1), "the payment's own amount and currency");

        calls.clear();
        bodies.clear();
        run(RazorpayHandler.CAPTURE_PAYMENT, Map.of("paymentId", "pay_9", "amount", 40000, "currency", "inr"), RUN);
        assertEquals(List.of("POST /payments/pay_9/capture"), calls);
        assertEquals(Map.of("amount", 40000, "currency", "INR"), bodies.get(0));

        calls.clear();
        answers.put("GET /payments/pay_9", "200:" + PAYMENT);
        answers.put("POST /payments/pay_9/capture", "400:{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"This payment has already been captured\"}}");
        assertEquals("captured", run(RazorpayHandler.CAPTURE_PAYMENT, Map.of("paymentId", "pay_9", "amount", 50000), RUN).get("status"));
        assertEquals(List.of("POST /payments/pay_9/capture", "GET /payments/pay_9"), calls);
    }

    @Test
    void cancellingALinkTwiceIsFineButAPaidLinkCantBeCancelled() throws Exception {
        String cancelled = LINK.replace("\"created\"", "\"cancelled\"");
        answers.put("POST /payment_links/plink_1/cancel", "200:" + cancelled);
        assertEquals("cancelled", run(RazorpayHandler.CANCEL_PAYMENT_LINK, Map.of("linkId", "plink_1"), RUN).get("status"));

        answers.put("POST /payment_links/plink_1/cancel", "400:{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"cannot cancel an already cancelled link\"}}");
        answers.put("GET /payment_links/plink_1", "200:" + cancelled);
        assertEquals("plink_1", run(RazorpayHandler.CANCEL_PAYMENT_LINK, Map.of("linkId", "plink_1"), RUN).get("id"), "already cancelled");

        answers.put("POST /payment_links/plink_1/cancel", "400:{\"error\":{\"code\":\"BAD_REQUEST_ERROR\",\"description\":\"cannot cancel or expire an already paid / partially paid link\"}}");
        answers.put("GET /payment_links/plink_1", "200:" + LINK.replace("\"created\"", "\"paid\""));
        assertTrue(assertThrows(PermanentStepException.class, () -> run(RazorpayHandler.CANCEL_PAYMENT_LINK, Map.of("linkId", "plink_1"), RUN))
                .getMessage().contains("already paid"));
        assertThrows(PermanentStepException.class, () -> run(RazorpayHandler.CANCEL_PAYMENT_LINK, Map.of("linkId", "pay_1"), RUN));
    }

    @Test
    void aCustomerIsCreatedOrTheExistingOneReturned() throws Exception {
        answers.put("POST /customers", "200:{\"id\":\"cust_1\",\"entity\":\"customer\",\"name\":\"Ada\",\"email\":\"ada@example.com\","
                + "\"contact\":\"9000000001\",\"gstin\":null,\"notes\":{},\"created_at\":1700000000}");
        Map<String, Object> out = run(RazorpayHandler.CREATE_CUSTOMER,
                Map.of("name", "Ada", "email", "ada@example.com", "contact", "9000000001", "notes", Map.of("plan", "pro")), RUN);
        assertEquals(Map.of("name", "Ada", "email", "ada@example.com", "contact", "9000000001", "fail_existing", "0",
                "notes", Map.of("plan", "pro")), bodies.get(0), "fail_existing=0: an existing customer comes back, not an error");
        assertEquals("cust_1", out.get("id"));
        assertTrue(assertThrows(PermanentStepException.class, () -> run(RazorpayHandler.CREATE_CUSTOMER, Map.of("email", "a@b.co"), RUN))
                .getMessage().contains("Name"));
        assertTrue(assertThrows(PermanentStepException.class, () -> run(RazorpayHandler.CREATE_CUSTOMER, Map.of("name", "A", "email", "x"), RUN))
                .getMessage().contains("isn't an email"));
    }

    private static final String ORDER = "{\"id\":\"order_1\",\"entity\":\"order\",\"amount\":50000,\"amount_due\":50000,"
            + "\"currency\":\"INR\",\"receipt\":\"stp_01jabc\",\"status\":\"created\",\"notes\":{\"autom8r_step\":\"stp_01jabc\"},"
            + "\"created_at\":1700000000}";

    @Test
    void anOrderIsCreatedWithTheStepRunAsReceiptAndNote() throws Exception {
        answers.put("POST /orders", "200:" + ORDER);
        Map<String, Object> out = run(RazorpayHandler.CREATE_ORDER, Map.of("amount", 50000, "notes", Map.of("cart", "7")), RUN);
        assertEquals(List.of("POST /orders"), calls, "a first attempt doesn't look for earlier ones");
        assertEquals(Map.of("amount", 50000, "currency", "INR", "receipt", "stp_01jabc",
                "notes", Map.of("cart", "7", "autom8r_step", "stp_01jabc")), bodies.get(0));
        assertEquals("order_1", out.get("id"));
        assertEquals(50000, out.get("amountDue"));
    }

    @Test
    void anOrderWhoseAnswerWasLostIsCheckedForBeforeTheNextTry() {
        answers.put("POST /orders", "502:{}");
        assertThrows(com.bxtralabs.pod.processor.service.handlers.UncertainStepException.class,
                () -> run(RazorpayHandler.CREATE_ORDER, Map.of("amount", 50000), RUN), "a 5xx may have created it");
    }

    @Test
    void aRetryFindsTheEarlierOrderInsteadOfMakingAnother() throws Exception {
        StepContext retry = new StepContext("stp_01jabc", 2, System.currentTimeMillis(), true);
        answers.put("GET /orders", "200:{\"entity\":\"collection\",\"count\":2,\"items\":["
                + ORDER.replace("order_1", "order_0").replace("\"autom8r_step\":\"stp_01jabc\"", "\"autom8r_step\":\"stp_other\"") + "," + ORDER + "]}");
        assertEquals("order_1", run(RazorpayHandler.CREATE_ORDER, Map.of("amount", 50000), retry).get("id"));
        assertEquals(List.of("GET /orders?receipt=stp_01jabc"), calls, "nothing created");
    }

    @Test
    void aRetryKeepsLookingWhileRazorpaysSearchMayStillMissTheOrder() throws Exception {
        handler = new RazorpayHandler(json, base, 1_200);
        StepContext retry = new StepContext("stp_01jabc", 2, System.currentTimeMillis(), true);
        answers.put("GET /orders", "200:{\"entity\":\"collection\",\"count\":0,\"items\":[]}");
        answers.put("POST /orders", "200:" + ORDER);
        long started = System.currentTimeMillis();
        assertEquals("order_1", run(RazorpayHandler.CREATE_ORDER, Map.of("amount", 50000), retry).get("id"));
        assertTrue(System.currentTimeMillis() - started >= 1_000, "waited for the search to catch up");
        assertEquals("POST /orders", calls.get(calls.size() - 1));
        assertTrue(calls.stream().filter(c -> c.startsWith("GET /orders")).count() >= 2, "searched again before creating");
    }

    @Test
    void badOrderSettingsFailBeforeCallingRazorpay() {
        assertThrows(PermanentStepException.class, () -> run(RazorpayHandler.CREATE_ORDER, Map.of("amount", 99), RUN));
        assertThrows(PermanentStepException.class, () -> run(RazorpayHandler.CREATE_ORDER, Map.of("amount", 500, "receipt", "x".repeat(41)), RUN));
        assertThrows(PermanentStepException.class, () -> run(RazorpayHandler.CREATE_ORDER, Map.of("amount", 500, "currency", "rupee"), RUN));
        assertTrue(calls.isEmpty());
    }

    @Test
    void aRefundWithATestKeySaysTestModeCantRefund() throws Exception {
        answers.put("POST /payments/pay_9/refund", refundError(400, "invalid request sent"));
        String message = refundFails(Map.of("paymentId", "pay_9"));
        assertTrue(message.contains("doesn't allow refunds in test mode"), message);

        // A live key with the same answer just passes Razorpay's words on.
        GraphNode node = new GraphNode("a", "action", "Razorpay", "item", "Step", RazorpayHandler.REFUND_PAYMENT, Map.of(), null,
                "app_razorpay", "con_1", null);
        StepCredentials live = new StepCredentials("con_1", "app_razorpay", "TOKEN", Map.of("keyId", "rzp_live_AbCd1234", "keySecret", "shh"));
        String liveMessage = assertThrows(PermanentStepException.class,
                () -> handler.execute(node, Map.of("paymentId", "pay_9"), live, RUN)).getMessage();
        assertEquals("Razorpay refused the request: invalid request sent", liveMessage);
    }
}

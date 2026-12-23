package com.bxtralabs.pod.processor.service.handlers.razorpay;

import com.bxtralabs.pod.processor.model.graph.GraphNode;
import com.bxtralabs.pod.processor.service.handlers.AccountRejectedException;
import com.bxtralabs.pod.processor.service.handlers.ActionHandler;
import com.bxtralabs.pod.processor.service.handlers.AppCalls;
import com.bxtralabs.pod.processor.service.handlers.PermanentStepException;
import com.bxtralabs.pod.processor.service.handlers.StepContext;
import com.bxtralabs.pod.processor.service.handlers.StepCredentials;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

// Razorpay actions, through the step's Razorpay connection (Key ID + Key secret, Basic auth):
//   razorpay.create_payment_link  amount (paise), currency?, description?, customerName?, customerEmail?,
//                                 customerContact?, notify? (none/email/sms/both), expiresInDays?,
//                                 referenceId?, notes?
//                                 -> {id, shortUrl, status, amount, currency, referenceId, description, expireBy}
// Not twice: Razorpay has no idempotency key for payment links, but refuses a second link with a
// reference_id already used. Every link carries one (the user's, or this step run's id) and a note
// naming the step run (autom8r_step). A retry simply creates again; if Razorpay says the reference
// is taken, the link with it is looked up, and returned if this step run made it (an earlier
// attempt whose answer was lost), else the step fails: someone else's link has that reference.
// So a lost answer or a 5xx is an ordinary retry.
//   razorpay.refund_payment       paymentId (pay_...), amount? (paise; empty = all of it), speed? (normal/optimum), notes?
//                                 -> {id, status, amount, currency, paymentId, speed, receipt, createdAt}
// Not twice: the step run's id is both the X-Refund-Idempotency key (Razorpay makes the refund
// once per key) and the refund's receipt (Razorpay refuses a second refund on a payment with the
// same receipt), for when a retry comes after Razorpay has forgotten the key. If Razorpay says
// the receipt is a duplicate, or the payment is already refunded, the payment's refunds are
// checked for ours, which an earlier attempt made, and that is returned.
//   razorpay.fetch_payment        paymentId -> the payment (paymentOutput)
//   razorpay.capture_payment      paymentId, amount? (empty = the whole payment), currency? -> the payment
//                                 Capturing twice is harmless: "already been captured" returns the payment.
//   razorpay.cancel_payment_link  linkId (plink_...) -> the link. Already cancelled returns it too.
//   razorpay.create_customer      name, email?, contact?, gstin?, notes? -> {id, name, email, contact, gstin, createdAt}
//                                 With fail_existing=0 Razorpay returns the customer with that email and
//                                 phone if there is one, so a retry gets the same customer.
//   razorpay.create_order         amount (paise), currency?, receipt?, notes?
//                                 -> {id, amount, amountDue, currency, receipt, status, createdAt}
//                                 Razorpay takes the same receipt twice and its order search lags (about
//                                 25s, seen in test mode), so: a lost answer or a 5xx makes the next attempt
//                                 check first (UncertainStepException), and that check searches for the order
//                                 by receipt and our note until a minute after the first attempt began.
@Component
@Order(1)
public class RazorpayHandler implements ActionHandler {

    public static final String CREATE_PAYMENT_LINK = "razorpay.create_payment_link";
    public static final String REFUND_PAYMENT = "razorpay.refund_payment";
    public static final String FETCH_PAYMENT = "razorpay.fetch_payment";
    public static final String CAPTURE_PAYMENT = "razorpay.capture_payment";
    public static final String CANCEL_PAYMENT_LINK = "razorpay.cancel_payment_link";
    public static final String CREATE_CUSTOMER = "razorpay.create_customer";
    public static final String CREATE_ORDER = "razorpay.create_order";
    private static final java.util.Set<String> TYPES = java.util.Set.of(CREATE_PAYMENT_LINK, REFUND_PAYMENT, FETCH_PAYMENT,
            CAPTURE_PAYMENT, CANCEL_PAYMENT_LINK, CREATE_CUSTOMER, CREATE_ORDER);
    private static final Pattern LINK = Pattern.compile("plink_[A-Za-z0-9]+");
    // How long after a create Razorpay's order search can still miss it (seen: under 25s), with margin.
    static final long ORDER_SEARCH_SETTLE_MS = 60_000;
    private static final Pattern PAYMENT = Pattern.compile("pay_[A-Za-z0-9]+");
    private static final int MAX_REFUND_NOTES = 15;
    static final String STEP_NOTE = "autom8r_step";
    private static final Pattern CURRENCY = Pattern.compile("[A-Z]{3}");
    private static final Pattern EMAIL = Pattern.compile("[^@\\s]+@[^@\\s]+\\.[^@\\s]+");
    // Razorpay allows 15 notes; one is ours.
    private static final int MAX_NOTES = 14;
    // A link lasts at most six months.
    private static final int MAX_DAYS = 180;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final JsonMapper jsonMapper;
    private final String apiBase;
    private final long orderSearchSettleMs;

    @org.springframework.beans.factory.annotation.Autowired
    public RazorpayHandler(JsonMapper jsonMapper, @Value("${connectors.razorpay.api-base:https://api.razorpay.com/v1}") String apiBase) {
        this(jsonMapper, apiBase, ORDER_SEARCH_SETTLE_MS);
    }

    RazorpayHandler(JsonMapper jsonMapper, String apiBase, long orderSearchSettleMs) {
        this.jsonMapper = jsonMapper;
        this.apiBase = apiBase.replaceAll("/+$", "");
        this.orderSearchSettleMs = orderSearchSettleMs;
    }

    @Override
    public boolean supports(GraphNode node) {
        return TYPES.contains(node.type());
    }

    @Override
    public Map<String, Object> execute(GraphNode node, Map<String, Object> input) throws Exception {
        return execute(node, input, null);
    }

    @Override
    public Map<String, Object> execute(GraphNode node, Map<String, Object> input, StepCredentials credentials) throws Exception {
        return execute(node, input, credentials, null);
    }

    @Override
    public Map<String, Object> execute(GraphNode node, Map<String, Object> input, StepCredentials credentials,
                                       StepContext context) throws Exception {
        String keyId = credentials == null ? null : credentials.get("keyId");
        String keySecret = credentials == null ? null : credentials.get("keySecret");
        if (keyId == null || keyId.isBlank() || keySecret == null || keySecret.isBlank()) {
            throw new PermanentStepException("This step needs a Razorpay account. Choose one in the step's setup.");
        }
        String auth = "Basic " + Base64.getEncoder().encodeToString((keyId + ":" + keySecret).getBytes(StandardCharsets.UTF_8));
        // Steps always run with a context; a random id just keeps the call valid without one.
        String stepRun = context == null ? "a8r_" + UUID.randomUUID().toString().replace("-", "") : context.stepRunId();
        return switch (node.type()) {
            case REFUND_PAYMENT -> refund(auth, input, stepRun, keyId.startsWith("rzp_test_"));
            case FETCH_PAYMENT -> paymentOutput(payment(auth, paymentId(input)));
            case CAPTURE_PAYMENT -> capture(auth, input);
            case CANCEL_PAYMENT_LINK -> cancelLink(auth, input);
            case CREATE_CUSTOMER -> createCustomer(auth, input);
            case CREATE_ORDER -> createOrder(auth, input, stepRun, context);
            default -> createPaymentLink(auth, input, stepRun);
        };
    }

    // ---- payments ----

    private static String paymentId(Map<String, Object> input) throws PermanentStepException {
        String payment = text(input.get("paymentId"));
        if (!PAYMENT.matcher(payment).matches()) {
            throw new PermanentStepException(payment.isEmpty() ? "Which payment? Set Payment ID"
                    : "\"" + abbreviate(payment) + "\" isn't a Razorpay payment ID (pay_...)");
        }
        return payment;
    }

    private Map<?, ?> payment(String auth, String payment) throws Exception {
        Response r = send(HttpRequest.newBuilder(URI.create(apiBase + "/payments/" + payment)).GET(), auth);
        if (r.status() == 404) {
            throw new PermanentStepException("Razorpay couldn't find payment " + payment);
        }
        if (!r.ok()) {
            throw refused(r);
        }
        return r.body();
    }

    private Map<String, Object> capture(String auth, Map<String, Object> input) throws Exception {
        String payment = paymentId(input);
        long amount;
        String currency = text(input.get("currency")).toUpperCase(Locale.ROOT);
        if (text(input.get("amount")).isEmpty()) {
            Map<?, ?> p = payment(auth, payment);
            if (!(p.get("amount") instanceof Number n)) {
                throw new IllegalStateException("Razorpay didn't say payment " + payment + "'s amount; will try again");
            }
            amount = n.longValue();
            if (currency.isEmpty()) currency = String.valueOf(p.get("currency"));
        } else {
            amount = whole(input.get("amount"), "Amount");
        }
        if (currency.isEmpty()) currency = "INR";
        if (!CURRENCY.matcher(currency).matches()) {
            throw new PermanentStepException("Currency must be a three-letter code like INR, not \"" + abbreviate(currency) + "\"");
        }
        Response r = send(HttpRequest.newBuilder(URI.create(apiBase + "/payments/" + payment + "/capture"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(Map.of("amount", amount, "currency", currency)))), auth);
        if (r.ok()) {
            return paymentOutput(r.body());
        }
        if (r.status() == 404) {
            throw new PermanentStepException("Razorpay couldn't find payment " + payment);
        }
        if (r.status() == 400 && r.description().toLowerCase(Locale.ROOT).contains("already been captured")) {
            // Captured already (by an earlier attempt, or automatically): nothing left to do.
            return paymentOutput(payment(auth, payment));
        }
        throw refused(r);
    }

    private static Map<String, Object> paymentOutput(Map<?, ?> p) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", p.get("id"));
        out.put("amount", p.get("amount"));
        out.put("currency", p.get("currency"));
        out.put("status", p.get("status"));
        out.put("method", p.get("method"));
        out.put("captured", p.get("captured"));
        out.put("amountRefunded", p.get("amount_refunded"));
        out.put("refundStatus", p.get("refund_status"));
        out.put("email", p.get("email"));
        out.put("contact", p.get("contact"));
        out.put("orderId", p.get("order_id"));
        out.put("description", p.get("description"));
        out.put("notes", p.get("notes") instanceof Map<?, ?> m ? m : Map.of());
        out.put("fee", p.get("fee"));
        out.put("tax", p.get("tax"));
        out.put("errorDescription", p.get("error_description"));
        out.put("createdAt", time(p.get("created_at")));
        return out;
    }

    // ---- payment links ----

    private Map<String, Object> cancelLink(String auth, Map<String, Object> input) throws Exception {
        String link = text(input.get("linkId"));
        if (!LINK.matcher(link).matches()) {
            throw new PermanentStepException(link.isEmpty() ? "Which payment link? Set Payment link ID"
                    : "\"" + abbreviate(link) + "\" isn't a Razorpay payment link ID (plink_...)");
        }
        Response r = send(HttpRequest.newBuilder(URI.create(apiBase + "/payment_links/" + link + "/cancel"))
                .POST(HttpRequest.BodyPublishers.noBody()), auth);
        if (r.ok()) {
            return output(r.body());
        }
        if (r.status() == 400) {
            // Cancelled already (by an earlier attempt, or by hand): that's what was asked.
            Response current = send(HttpRequest.newBuilder(URI.create(apiBase + "/payment_links/" + link)).GET(), auth);
            if (current.ok() && "cancelled".equals(current.body().get("status"))) {
                return output(current.body());
            }
        }
        if (r.status() == 404) {
            throw new PermanentStepException("Razorpay couldn't find payment link " + link);
        }
        throw refused(r);
    }

    // ---- customers ----

    private Map<String, Object> createCustomer(String auth, Map<String, Object> input) throws Exception {
        String name = text(input.get("name"));
        if (name.isEmpty()) {
            throw new PermanentStepException("Set the customer's Name");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        String email = text(input.get("email"));
        if (!email.isEmpty()) {
            if (!EMAIL.matcher(email).matches()) {
                throw new PermanentStepException("\"" + abbreviate(email) + "\" isn't an email address");
            }
            body.put("email", email);
        }
        String contact = text(input.get("contact"));
        if (!contact.isEmpty()) body.put("contact", contact);
        String gstin = text(input.get("gstin"));
        if (!gstin.isEmpty()) body.put("gstin", gstin);
        // The existing customer with this email and phone, rather than an error: retries get the same one.
        body.put("fail_existing", "0");
        Map<String, Object> notes = notes(input.get("notes"), MAX_REFUND_NOTES);
        if (!notes.isEmpty()) body.put("notes", notes);

        Response r = send(HttpRequest.newBuilder(URI.create(apiBase + "/customers"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(body))), auth);
        if (!r.ok()) {
            throw refused(r);
        }
        Map<?, ?> c = r.body();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", c.get("id"));
        out.put("name", c.get("name"));
        out.put("email", c.get("email"));
        out.put("contact", c.get("contact"));
        out.put("gstin", c.get("gstin"));
        out.put("createdAt", time(c.get("created_at")));
        return out;
    }

    // ---- orders ----

    private Map<String, Object> createOrder(String auth, Map<String, Object> input, String stepRun, StepContext context)
            throws Exception {
        String currency = text(input.get("currency")).toUpperCase(Locale.ROOT);
        if (currency.isEmpty()) currency = "INR";
        if (!CURRENCY.matcher(currency).matches()) {
            throw new PermanentStepException("Currency must be a three-letter code like INR, not \"" + abbreviate(currency) + "\"");
        }
        long amount = whole(input.get("amount"), "Amount");
        if ("INR".equals(currency) && amount < 100) {
            throw new PermanentStepException("Amount must be at least 100 paise (₹1), not " + amount
                    + ". It's in paise: 50000 = ₹500.");
        }
        String receipt = text(input.get("receipt"));
        if (receipt.isEmpty()) receipt = stepRun;
        if (receipt.length() > 40) {
            throw new PermanentStepException("Receipt can be at most 40 characters, not " + receipt.length());
        }
        Map<String, Object> notes = notes(input.get("notes"), MAX_NOTES);
        notes.put(STEP_NOTE, stepRun);

        if (context != null && context.mayHaveHappened()) {
            Map<?, ?> earlier = earlierOrder(auth, receipt, stepRun, context.firstStartedAt());
            if (earlier != null) {
                return orderOutput(earlier);
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", amount);
        body.put("currency", currency);
        body.put("receipt", receipt);
        body.put("notes", notes);
        Response r = send(HttpRequest.newBuilder(URI.create(apiBase + "/orders"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(body))), auth, true);
        if (!r.ok()) {
            throw refused(r);
        }
        return orderOutput(r.body());
    }

    // The order an earlier attempt of this step made, or null. Razorpay's search can miss an order
    // for a while after it's made, so a miss only counts once that while has passed.
    private Map<?, ?> earlierOrder(String auth, String receipt, String stepRun, long firstStartedAt) throws Exception {
        long until = firstStartedAt + orderSearchSettleMs;
        while (true) {
            Response r = send(HttpRequest.newBuilder(URI.create(apiBase + "/orders?receipt="
                    + URLEncoder.encode(receipt, StandardCharsets.UTF_8))).GET(), auth);
            if (!r.ok()) {
                throw refused(r);
            }
            List<?> items = r.body().get("items") instanceof List<?> l ? l : List.of();
            for (Object o : items) {
                if (o instanceof Map<?, ?> order && order.get("notes") instanceof Map<?, ?> n
                        && stepRun.equals(String.valueOf(n.get(STEP_NOTE)))) {
                    return order;
                }
            }
            long wait = until - System.currentTimeMillis();
            if (wait <= 0) {
                return null;
            }
            Thread.sleep(Math.min(wait, 5_000));
        }
    }

    private static Map<String, Object> orderOutput(Map<?, ?> o) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", o.get("id"));
        out.put("amount", o.get("amount"));
        out.put("amountDue", o.get("amount_due"));
        out.put("currency", o.get("currency"));
        out.put("receipt", o.get("receipt"));
        out.put("status", o.get("status"));
        out.put("createdAt", time(o.get("created_at")));
        return out;
    }

    private static Map<String, Object> notes(Object given, int max) throws PermanentStepException {
        Map<String, Object> notes = new LinkedHashMap<>();
        if (given instanceof Map<?, ?> m) {
            if (m.size() > max) {
                throw new PermanentStepException("Razorpay takes at most " + max + " notes here, not " + m.size());
            }
            m.forEach((k, v) -> notes.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        }
        return notes;
    }

    private static String time(Object unixSeconds) {
        return unixSeconds instanceof Number n && n.longValue() > 0 ? Instant.ofEpochSecond(n.longValue()).toString() : null;
    }

    private Map<String, Object> refund(String auth, Map<String, Object> input, String stepRun, boolean testMode) throws Exception {
        String payment = paymentId(input);
        Map<String, Object> body = new LinkedHashMap<>();
        if (!text(input.get("amount")).isEmpty()) {
            body.put("amount", whole(input.get("amount"), "Amount"));
        }
        String speed = text(input.get("speed")).toLowerCase(Locale.ROOT);
        if (speed.isEmpty()) speed = "normal";
        if (!List.of("normal", "optimum").contains(speed)) {
            throw new PermanentStepException("Speed must be normal or optimum, not \"" + abbreviate(speed) + "\"");
        }
        body.put("speed", speed);
        body.put("receipt", stepRun);
        if (input.get("notes") instanceof Map<?, ?> given && !given.isEmpty()) {
            if (given.size() > MAX_REFUND_NOTES) {
                throw new PermanentStepException("Razorpay takes at most " + MAX_REFUND_NOTES + " notes, not " + given.size());
            }
            Map<String, Object> notes = new LinkedHashMap<>();
            given.forEach((k, v) -> notes.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
            body.put("notes", notes);
        }

        Response r = send(HttpRequest.newBuilder(URI.create(apiBase + "/payments/" + payment + "/refund"))
                .header("Content-Type", "application/json")
                .header("X-Refund-Idempotency", stepRun)
                .POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(body))), auth);
        if (r.ok()) {
            return refundOutput(r.body());
        }
        String d = r.description().toLowerCase(Locale.ROOT);
        if (r.status() == 409) {
            if (d.contains("in progress")) {
                throw new IllegalStateException("Razorpay is still working on this step's earlier try; will try again");
            }
            throw new PermanentStepException("Razorpay saw this step's earlier try with different settings, so it won't "
                    + "repeat it with these (" + r.description() + ")");
        }
        if (r.status() == 404) {
            throw new PermanentStepException("Razorpay couldn't find payment " + payment);
        }
        boolean duplicate = d.contains("duplicate receipt");
        if (r.status() == 400 && (duplicate || d.contains("fully refunded") || d.contains("greater than amount captured")
                || d.contains("already been processed"))) {
            Map<?, ?> ours = ourRefund(auth, payment, stepRun);
            if (ours != null) {
                return refundOutput(ours);
            }
            if (duplicate) {
                // Refused as ours, but not listed yet: ask again later rather than guess.
                throw new IllegalStateException("Razorpay says this step already refunded " + payment
                        + " but doesn't list the refund yet; will try again");
            }
        }
        // Test mode can't make refunds, and Razorpay says only this.
        if (testMode && r.status() == 400 && d.contains("invalid request sent")) {
            throw new PermanentStepException("Razorpay doesn't allow refunds in test mode (it answered \"" + r.description()
                    + "\"). This step works with a live key.");
        }
        throw refused(r);
    }

    // The refund an earlier attempt of this step made on the payment (its receipt), or null.
    private Map<?, ?> ourRefund(String auth, String payment, String stepRun) throws Exception {
        Response r = send(HttpRequest.newBuilder(URI.create(apiBase + "/payments/" + payment + "/refunds?count=100")).GET(), auth);
        if (!r.ok()) {
            throw refused(r);
        }
        List<?> items = r.body().get("items") instanceof List<?> l ? l : List.of();
        for (Object o : items) {
            if (o instanceof Map<?, ?> refund && stepRun.equals(String.valueOf(refund.get("receipt")))) {
                return refund;
            }
        }
        return null;
    }

    private static Map<String, Object> refundOutput(Map<?, ?> refund) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", refund.get("id"));
        out.put("status", refund.get("status"));
        out.put("amount", refund.get("amount"));
        out.put("currency", refund.get("currency"));
        out.put("paymentId", refund.get("payment_id"));
        out.put("speed", refund.get("speed_processed"));
        out.put("receipt", refund.get("receipt"));
        out.put("createdAt", refund.get("created_at") instanceof Number n ? Instant.ofEpochSecond(n.longValue()).toString() : null);
        return out;
    }

    private Map<String, Object> createPaymentLink(String auth, Map<String, Object> input, String stepRun) throws Exception {
        String currency = text(input.get("currency")).toUpperCase(Locale.ROOT);
        if (currency.isEmpty()) currency = "INR";
        if (!CURRENCY.matcher(currency).matches()) {
            throw new PermanentStepException("Currency must be a three-letter code like INR, not \"" + abbreviate(currency) + "\"");
        }
        long amount = whole(input.get("amount"), "Amount");
        if ("INR".equals(currency) && amount < 100) {
            throw new PermanentStepException("Amount must be at least 100 paise (₹1), not " + amount
                    + ". It's in paise: 50000 = ₹500.");
        }
        String reference = text(input.get("referenceId"));
        if (reference.isEmpty()) reference = stepRun;
        if (reference.length() > 40) {
            throw new PermanentStepException("Reference ID can be at most 40 characters, not " + reference.length());
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", amount);
        body.put("currency", currency);
        body.put("reference_id", reference);
        String description = text(input.get("description"));
        if (!description.isEmpty()) body.put("description", description);

        Map<String, Object> customer = new LinkedHashMap<>();
        String name = text(input.get("customerName"));
        String email = text(input.get("customerEmail"));
        String contact = text(input.get("customerContact"));
        if (!email.isEmpty() && !EMAIL.matcher(email).matches()) {
            throw new PermanentStepException("\"" + abbreviate(email) + "\" isn't an email address");
        }
        if (!name.isEmpty()) customer.put("name", name);
        if (!email.isEmpty()) customer.put("email", email);
        if (!contact.isEmpty()) customer.put("contact", contact);
        if (!customer.isEmpty()) body.put("customer", customer);

        String notify = text(input.get("notify")).toLowerCase(Locale.ROOT);
        if (!notify.isEmpty() && !List.of("none", "email", "sms", "both").contains(notify)) {
            throw new PermanentStepException("Notify must be none, email, sms or both, not \"" + abbreviate(notify) + "\"");
        }
        boolean byEmail = notify.equals("email") || notify.equals("both");
        boolean bySms = notify.equals("sms") || notify.equals("both");
        if (byEmail && email.isEmpty()) {
            throw new PermanentStepException("To email the link, set the customer's email");
        }
        if (bySms && contact.isEmpty()) {
            throw new PermanentStepException("To text the link, set the customer's phone");
        }
        body.put("notify", Map.of("email", byEmail, "sms", bySms));

        if (!text(input.get("expiresInDays")).isEmpty()) {
            long days = whole(input.get("expiresInDays"), "Expires in (days)");
            if (days > MAX_DAYS) {
                throw new PermanentStepException("A payment link can last at most " + MAX_DAYS + " days, not " + days);
            }
            body.put("expire_by", Instant.now().getEpochSecond() + days * 86400);
        }

        Map<String, Object> notes = new LinkedHashMap<>();
        if (input.get("notes") instanceof Map<?, ?> given) {
            if (given.size() > MAX_NOTES) {
                throw new PermanentStepException("Razorpay takes at most " + MAX_NOTES + " notes here, not " + given.size());
            }
            given.forEach((k, v) -> notes.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        }
        notes.put(STEP_NOTE, stepRun);
        body.put("notes", notes);

        Response created = send(HttpRequest.newBuilder(URI.create(apiBase + "/payment_links"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(body))), auth);
        if (created.ok()) {
            return output(created.body());
        }
        if (created.status() == 400 && referenceTaken(created.description())) {
            return earlierAttempt(auth, reference, stepRun);
        }
        throw refused(created);
    }

    // Razorpay refused the reference as already used: the link with it is ours if an earlier
    // attempt of this step made it.
    private Map<String, Object> earlierAttempt(String auth, String reference, String stepRun) throws Exception {
        Response found = send(HttpRequest.newBuilder(URI.create(apiBase + "/payment_links?reference_id="
                + URLEncoder.encode(reference, StandardCharsets.UTF_8))).GET(), auth);
        if (!found.ok()) {
            throw refused(found);
        }
        List<?> links = found.body().get("payment_links") instanceof List<?> l ? l : List.of();
        Map<?, ?> other = null;
        for (Object o : links) {
            if (!(o instanceof Map<?, ?> link) || !reference.equals(String.valueOf(link.get("reference_id")))) continue;
            if (link.get("notes") instanceof Map<?, ?> notes && stepRun.equals(String.valueOf(notes.get(STEP_NOTE)))) {
                return output(link);
            }
            other = link;
        }
        if (other == null) {
            // Refused as taken, but not listed yet: ask again later rather than guess.
            throw new IllegalStateException("Razorpay says reference " + reference + " is taken but doesn't list its link yet; will try again");
        }
        throw new PermanentStepException("A Razorpay payment link with reference " + reference + " already exists ("
                + other.get("id") + "). Use another Reference ID, or leave it empty.");
    }

    // Razorpay's answer (seen in test mode): "payment link with given reference_id: <ref> already
    // exists. Please create a payment link with a different reference_id". Its docs word it "An
    // existing reference id has been passed."
    private static boolean referenceTaken(String description) {
        String d = description.toLowerCase(Locale.ROOT);
        return (d.contains("reference_id") || d.contains("reference id"))
                && (d.contains("already exists") || d.contains("existing reference"));
    }

    private Map<String, Object> output(Map<?, ?> link) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", link.get("id"));
        out.put("shortUrl", link.get("short_url"));
        out.put("status", link.get("status"));
        out.put("amount", link.get("amount"));
        out.put("currency", link.get("currency"));
        out.put("referenceId", link.get("reference_id"));
        out.put("description", link.get("description"));
        out.put("expireBy", link.get("expire_by") instanceof Number n && n.longValue() > 0
                ? Instant.ofEpochSecond(n.longValue()).toString() : null);
        return out;
    }

    private record Response(int status, Map<?, ?> body, String description) {
        boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    // Retrying is always safe here (a second create is refused by its reference), so a lost answer
    // is an ordinary retry (creates=false), and so are rate limits and Razorpay's own errors.
    private Response send(HttpRequest.Builder request, String auth) throws Exception {
        return send(request, auth, false);
    }

    // creates: a call that makes something a repeat would make again (an order): a lost answer or a
    // 5xx is then UncertainStepException, so the next attempt checks first.
    private Response send(HttpRequest.Builder request, String auth, boolean creates) throws Exception {
        HttpResponse<String> response = AppCalls.send(http, request.timeout(Duration.ofSeconds(30))
                .header("Authorization", auth)
                .header("Accept", "application/json")
                .build(), "Razorpay", creates);
        int status = response.statusCode();
        if (status == 429) {
            throw new IllegalStateException("Razorpay rate limit reached; will try again");
        }
        if (status >= 500 && creates) {
            throw AppCalls.uncertainServerError("Razorpay", status, "the order");
        }
        if (status >= 500) {
            throw new IllegalStateException("Razorpay had an internal problem (HTTP " + status + "); will try again");
        }
        Map<?, ?> body;
        try {
            body = jsonMapper.readValue(response.body(), Map.class);
        } catch (RuntimeException notJson) {
            throw new IllegalStateException("Razorpay answered HTTP " + status + " with something unexpected; will try again");
        }
        Map<?, ?> error = body.get("error") instanceof Map<?, ?> e ? e : Map.of();
        String description = error.get("description") == null ? "HTTP " + status : String.valueOf(error.get("description"));
        return new Response(status, body, description);
    }

    private static Exception refused(Response r) {
        String d = r.description().toLowerCase(Locale.ROOT);
        if (r.status() == 401 || d.contains("api key provided is invalid") || d.contains("authentication failed")) {
            return new AccountRejectedException("Razorpay no longer accepts this account's API key (" + r.description()
                    + "). Make a new key and reconnect the account.");
        }
        return new PermanentStepException("Razorpay refused the request: " + r.description());
    }

    // A whole number above zero.
    private static long whole(Object value, String label) throws PermanentStepException {
        try {
            BigDecimal n = new BigDecimal(text(value));
            if (n.scale() > 0 && n.stripTrailingZeros().scale() > 0) {
                throw new PermanentStepException(label + " must be a whole number" + (label.equals("Amount")
                        ? " in paise (50000 = ₹500), not " + text(value) : ", not " + text(value)));
            }
            long v = n.longValueExact();
            if (v <= 0) {
                throw new PermanentStepException(label + " must be more than 0, not " + v);
            }
            return v;
        } catch (NumberFormatException | ArithmeticException e) {
            throw new PermanentStepException(label + " must be a whole number, not \"" + abbreviate(text(value)) + "\"");
        }
    }

    private static String abbreviate(String s) {
        return s.length() <= 200 ? s : s.substring(0, 200) + "…";
    }

    private static String text(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }
}

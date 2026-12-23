package com.bxtralabs.pod.connector.triggers;

import com.bxtralabs.pod.connector.connections.CredentialCipher;
import com.bxtralabs.pod.connector.model.TriggerSubscription;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

// Razorpay triggers, one webhook per workflow:
//   trg_razorpay_payment_captured   payment.captured
//   trg_razorpay_payment_link_paid  payment_link.paid
// Razorpay only lets partners add webhooks through its API, so the user adds this one by hand
// (Dashboard -> Account & Settings -> Webhooks) with the URL, secret and event the trigger panel
// shows. Both are kept the same for the life of the workflow, so editing the trigger or turning the
// workflow off and on doesn't break the webhook they added: the URL names the workflow (hookKey),
// and the secret is derived from the workflow id with a key derived from the server's encryption key,
// so nothing needs to outlive the subscription. Nothing is registered with Razorpay, so there's
// nothing to remove either; events for a workflow that's off are answered and ignored.
// Also turns an event into the trigger's data (toTriggerBody), or empty for events it ignores.
@Component
public class RazorpayTriggers implements AppTriggerRegistrar {

    public static final String PAYMENT_CAPTURED = "trg_razorpay_payment_captured";
    public static final String PAYMENT_LINK_PAID = "trg_razorpay_payment_link_paid";
    static final String SECRET_PURPOSE = "razorpay-webhook-secret";

    private final CredentialCipher cipher;

    public RazorpayTriggers(CredentialCipher cipher) {
        this.cipher = cipher;
    }

    @Override
    public boolean supports(String appId) {
        return "app_razorpay".equals(appId);
    }

    @Override
    public String hookKey(TriggerSubscription s) {
        return s.getWorkflowId();
    }

    static String event(String triggerId) {
        return PAYMENT_LINK_PAID.equals(triggerId) ? "payment_link.paid" : "payment.captured";
    }

    // The same for every subscription of one workflow, and unguessable without the server's key.
    String secretFor(String workflowId) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(cipher.deriveKey(SECRET_PURPOSE), "HmacSHA256"));
            byte[] full = mac.doFinal(workflowId.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(Arrays.copyOf(full, 24));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    @Override
    public Registration register(TriggerSubscription s, Map<String, String> credentials, String hookUrl, String secret) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("webhookUrl", hookUrl);
        meta.put("event", event(s.getTriggerId()));
        String keyId = credentials.get("keyId");
        meta.put("mode", keyId != null && keyId.startsWith("rzp_live_") ? "live" : "test");
        s.setMeta(meta);
        return new Registration(null, secretFor(s.getWorkflowId()));
    }

    @Override
    public void unregister(TriggerSubscription s, Map<String, String> credentials) {
        // Nothing was registered with Razorpay: the user removes the webhook in the dashboard.
    }

    // The trigger's data for an event, or empty when it isn't the trigger's event.
    public Optional<Map<String, Object>> toTriggerBody(String triggerId, Map<?, ?> event) {
        if (!event(triggerId).equals(event.get("event")) || !(event.get("payload") instanceof Map<?, ?> payload)) {
            return Optional.empty();
        }
        Map<?, ?> payment = entity(payload, "payment");
        Map<String, Object> out = new LinkedHashMap<>();
        if (PAYMENT_LINK_PAID.equals(triggerId)) {
            Map<?, ?> link = entity(payload, "payment_link");
            if (link == null) return Optional.empty();
            Map<?, ?> customer = link.get("customer") instanceof Map<?, ?> c ? c : Map.of();
            out.put("linkId", link.get("id"));
            out.put("referenceId", link.get("reference_id"));
            out.put("shortUrl", link.get("short_url"));
            out.put("description", link.get("description"));
            out.put("amount", link.get("amount_paid") != null ? link.get("amount_paid") : link.get("amount"));
            out.put("currency", link.get("currency"));
            out.put("paymentId", payment == null ? null : payment.get("id"));
            out.put("customerName", customer.get("name"));
            out.put("customerEmail", customer.get("email"));
            out.put("customerContact", customer.get("contact"));
            out.put("notes", notes(link.get("notes")));
            out.put("paidAt", time(payment == null ? event.get("created_at") : payment.get("created_at")));
        } else {
            if (payment == null) return Optional.empty();
            out.put("id", payment.get("id"));
            out.put("amount", payment.get("amount"));
            out.put("currency", payment.get("currency"));
            out.put("status", payment.get("status"));
            out.put("method", payment.get("method"));
            out.put("email", payment.get("email"));
            out.put("contact", payment.get("contact"));
            out.put("orderId", payment.get("order_id"));
            out.put("description", payment.get("description"));
            out.put("notes", notes(payment.get("notes")));
            out.put("createdAt", time(payment.get("created_at")));
        }
        return Optional.of(out);
    }

    private static Map<?, ?> entity(Map<?, ?> payload, String name) {
        return payload.get(name) instanceof Map<?, ?> wrapper && wrapper.get("entity") instanceof Map<?, ?> e ? e : null;
    }

    // Razorpay sends notes as an object, or as an empty array when there are none.
    private static Map<?, ?> notes(Object notes) {
        return notes instanceof Map<?, ?> m ? m : Map.of();
    }

    private static String time(Object unixSeconds) {
        return unixSeconds instanceof Number n ? Instant.ofEpochSecond(n.longValue()).toString() : null;
    }
}

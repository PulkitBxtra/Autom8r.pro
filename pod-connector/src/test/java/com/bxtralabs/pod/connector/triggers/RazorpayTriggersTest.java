package com.bxtralabs.pod.connector.triggers;

import com.bxtralabs.pod.connector.connections.CredentialCipher;
import com.bxtralabs.pod.connector.model.TriggerSubscription;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RazorpayTriggersTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private static CredentialCipher cipher() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        return new CredentialCipher(Base64.getEncoder().encodeToString(key), JSON);
    }

    private final CredentialCipher serverCipher = cipher();
    private final RazorpayTriggers triggers = new RazorpayTriggers(serverCipher);

    private Map<?, ?> event(String json) {
        return JSON.readValue(json, Map.class);
    }

    @Test
    void eachWorkflowHasItsOwnSecretThatNeverChanges() {
        String secret = triggers.secretFor("wfl_1");
        assertEquals(48, secret.length());
        assertTrue(secret.matches("[0-9a-f]+"));
        assertEquals(secret, triggers.secretFor("wfl_1"));
        assertEquals(secret, new RazorpayTriggers(serverCipher).secretFor("wfl_1"), "same server key, same secret");
        assertNotEquals(secret, triggers.secretFor("wfl_2"));
        assertNotEquals(secret, new RazorpayTriggers(cipher()).secretFor("wfl_1"), "another server's key");
    }

    @Test
    void registeringAsksNothingOfRazorpayAndSaysWhatToAdd() {
        TriggerSubscription s = new TriggerSubscription();
        s.setId("tsub_1");
        s.setWorkflowId("wfl_1");
        s.setTriggerId(RazorpayTriggers.PAYMENT_LINK_PAID);
        assertEquals("wfl_1", triggers.hookKey(s), "the URL names the workflow, not the subscription");

        AppTriggerRegistrar.Registration r = triggers.register(s, Map.of("keyId", "rzp_live_AbCd1234", "keySecret", "x"),
                "https://hooks.example.com/hooks/razorpay/wfl_1", "random-ignored");
        assertNull(r.externalId(), "nothing to remove later");
        assertEquals(triggers.secretFor("wfl_1"), r.secret());
        assertEquals(Map.of("webhookUrl", "https://hooks.example.com/hooks/razorpay/wfl_1", "event", "payment_link.paid", "mode", "live"),
                s.getMeta());
    }

    @Test
    void aCapturedPaymentBecomesTheTriggersData() {
        Map<String, Object> out = triggers.toTriggerBody(RazorpayTriggers.PAYMENT_CAPTURED, event("""
                {"entity":"event","event":"payment.captured","payload":{"payment":{"entity":{
                  "id":"pay_1","amount":50000,"currency":"INR","status":"captured","method":"upi",
                  "email":"ada@example.com","contact":"+919999999999","order_id":"order_1",
                  "description":"Order 42","notes":[],"created_at":1700000000}}}}""")).orElseThrow();
        assertEquals("pay_1", out.get("id"));
        assertEquals(50000, out.get("amount"));
        assertEquals("upi", out.get("method"));
        assertEquals("order_1", out.get("orderId"));
        assertEquals(Map.of(), out.get("notes"), "Razorpay's empty notes are an array");
        assertEquals("2023-11-14T22:13:20Z", out.get("createdAt"));
    }

    @Test
    void aPaidPaymentLinkBecomesTheTriggersData() {
        Map<String, Object> out = triggers.toTriggerBody(RazorpayTriggers.PAYMENT_LINK_PAID, event("""
                {"entity":"event","event":"payment_link.paid","payload":{
                  "payment_link":{"entity":{"id":"plink_1","reference_id":"inv-42","short_url":"https://rzp.io/i/abc",
                    "description":"Invoice 42","amount":100000,"amount_paid":100000,"currency":"INR",
                    "customer":{"name":"Ada","email":"ada@example.com","contact":"+919999999999"},"notes":{"plan":"pro"}}},
                  "payment":{"entity":{"id":"pay_2","created_at":1700000000}}}}""")).orElseThrow();
        assertEquals("plink_1", out.get("linkId"));
        assertEquals("inv-42", out.get("referenceId"));
        assertEquals("https://rzp.io/i/abc", out.get("shortUrl"));
        assertEquals(100000, out.get("amount"));
        assertEquals("pay_2", out.get("paymentId"));
        assertEquals("Ada", out.get("customerName"));
        assertEquals(Map.of("plan", "pro"), out.get("notes"));
        assertEquals("2023-11-14T22:13:20Z", out.get("paidAt"));
    }

    @Test
    void otherEventsAndOddShapesAreIgnored() {
        assertTrue(triggers.toTriggerBody(RazorpayTriggers.PAYMENT_CAPTURED,
                event("{\"event\":\"payment.failed\",\"payload\":{\"payment\":{\"entity\":{\"id\":\"pay_1\"}}}}")).isEmpty());
        assertTrue(triggers.toTriggerBody(RazorpayTriggers.PAYMENT_LINK_PAID,
                event("{\"event\":\"payment.captured\",\"payload\":{\"payment\":{\"entity\":{\"id\":\"pay_1\"}}}}")).isEmpty());
        assertTrue(triggers.toTriggerBody(RazorpayTriggers.PAYMENT_CAPTURED, event("{\"event\":\"payment.captured\"}")).isEmpty());
        assertTrue(triggers.toTriggerBody(RazorpayTriggers.PAYMENT_LINK_PAID,
                event("{\"event\":\"payment_link.paid\",\"payload\":{\"payment\":{\"entity\":{\"id\":\"pay_1\"}}}}")).isEmpty());
    }
}

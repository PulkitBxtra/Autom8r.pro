package com.bxtralabs.pod.connector.triggers;

import com.bxtralabs.pod.connector.common.NotFoundException;
import com.bxtralabs.pod.connector.connections.CredentialCipher;
import com.bxtralabs.pod.connector.connections.TokenService;
import com.bxtralabs.pod.connector.model.Connection;
import com.bxtralabs.pod.connector.model.TriggerSubscription;
import com.bxtralabs.pod.connector.repository.ConnectionRepository;
import com.bxtralabs.pod.connector.repository.TriggerDeliveryRepository;
import com.bxtralabs.pod.connector.repository.TriggerSubscriptionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TriggerServiceTest {

    private final JsonMapper json = JsonMapper.builder().build();
    private final TriggerSubscriptionRepository subs = mock(TriggerSubscriptionRepository.class);
    private final TriggerDeliveryRepository deliveries = mock(TriggerDeliveryRepository.class);
    private final ConnectionRepository connections = mock(ConnectionRepository.class);
    private final TokenService tokens = mock(TokenService.class);
    private final GitHubTriggers github = mock(GitHubTriggers.class);
    private final SlackTriggers slack = mock(SlackTriggers.class);
    private final StripeTriggers stripe = new StripeTriggers(JsonMapper.builder().build(), "http://unused");
    private final TrelloTriggers trello = mock(TrelloTriggers.class);
    private final NotionTriggers notion = mock(NotionTriggers.class);
    private final RunStarter runs = mock(RunStarter.class);
    private static final String SLACK_SERVER_SECRET = "server-signing-secret";
    private final Map<String, TriggerSubscription> db = new LinkedHashMap<>();
    private final Set<String> seenDeliveries = new HashSet<>();
    private CredentialCipher cipher;
    private TriggerService service;

    @BeforeEach
    void setUp() throws Exception {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        cipher = new CredentialCipher(Base64.getEncoder().encodeToString(key), json);
        service = service("https://hooks.example.com/");

        when(github.supports("app_github")).thenReturn(true);
        when(github.hookKey(any())).thenCallRealMethod();
        when(slack.hookKey(any())).thenCallRealMethod();
        when(subs.save(any())).thenAnswer(inv -> {
            TriggerSubscription s = inv.getArgument(0);
            if (s.getId() == null) s.setId("tsub_" + (db.size() + 1));
            db.put(s.getId(), s);
            return s;
        });
        when(subs.findById(any())).thenAnswer(inv -> Optional.ofNullable(db.get((String) inv.getArgument(0))));
        when(subs.findByWorkflowId(any())).thenAnswer(inv -> db.values().stream()
                .filter(s -> s.getWorkflowId().equals(inv.getArgument(0))).findFirst());
        doAnswer(inv -> db.remove(((TriggerSubscription) inv.getArgument(0)).getId())).when(subs).delete(any());
        when(deliveries.recordNew(any(), any(), anyLong())).thenAnswer(inv -> seenDeliveries.add(inv.getArgument(0)) ? 1 : 0);
        doAnswer(inv -> seenDeliveries.remove((String) inv.getArgument(0))).when(deliveries).deleteById(any());

        Connection c = new Connection();
        c.setId("con_1");
        c.setUserId("usr_1");
        c.setAppId("app_github");
        when(connections.findById("con_1")).thenReturn(Optional.of(c));
        when(tokens.getValidCredentials("con_1")).thenReturn(Map.of("access_token", "gho_1"));
        when(github.register(any(), any(), any(), any())).thenReturn(new AppTriggerRegistrar.Registration("hook_77", null));
    }

    private TriggerService service(String publicUrl) {
        RazorpayTriggers razorpay = new RazorpayTriggers(cipher);
        return new TriggerService(subs, deliveries, connections, tokens, cipher, List.of(github, slack, stripe, razorpay), github, slack,
                stripe, trello, notion, razorpay, runs, json,
                publicUrl, SLACK_SERVER_SECRET, "notion-secret");
    }

    private TriggerService.Status subscribe(String repo) {
        return service.subscribe("wfl_1", "usr_1", "app_github", GitHubTriggers.NEW_ISSUE, "con_1", Map.of("repository", repo));
    }

    @Test
    void subscribingRegistersAHookAtThePublicAddressWithItsOwnSecret() throws Exception {
        TriggerService.Status status = subscribe("octo/app");
        assertEquals("ACTIVE", status.status());
        TriggerSubscription s = db.values().iterator().next();
        assertEquals("hook_77", s.getExternalId());
        String secret = cipher.decrypt(s.getSecret()).get("secret");
        verify(github).register(same(s), eq(Map.of("access_token", "gho_1")), eq("https://hooks.example.com/hooks/github/" + s.getId()), eq(secret));
        assertEquals(64, secret.length());
        assertFalse(s.getSecret().contains(secret), "stored encrypted");
    }

    @Test
    void savingTheSameTriggerAgainChangesNothingButANewRepositoryReplacesTheHook() throws Exception {
        subscribe("octo/app");
        subscribe("octo/app");
        verify(github, times(1)).register(any(), any(), any(), any());

        subscribe("octo/other");
        verify(github).unregister(argThat(s -> "hook_77".equals(s.getExternalId())), any());
        assertEquals(1, db.size());
        assertEquals(Map.of("repository", "octo/other"), db.values().iterator().next().getConfig());
    }

    @Test
    void setupProblemsComeBackAsTheReason() throws Exception {
        when(github.register(any(), any(), any(), any())).thenThrow(new TriggerSetupException("GitHub didn't let this account add a webhook"));
        TriggerService.Status status = subscribe("octo/app");
        assertEquals("ERROR", status.status());
        assertEquals("GitHub didn't let this account add a webhook", status.error());

        assertTrue(service("").subscribe("wfl_2", "usr_1", "app_github", GitHubTriggers.NEW_ISSUE, "con_1", Map.of())
                .error().contains("TRIGGERS_PUBLIC_URL"));
        assertTrue(service.subscribe("wfl_3", "usr_2", "app_github", GitHubTriggers.NEW_ISSUE, "con_1", Map.of())
                .error().contains("no longer exists"), "someone else's connection");
    }

    @Test
    void appsWithoutAppTriggersNeedNothing() {
        assertNull(service.subscribe("wfl_1", "usr_1", "app_webhook", "trg_webhook_catch", null, Map.of()));
        assertTrue(db.isEmpty());
    }

    @Test
    void turningOffRemovesTheHook() {
        subscribe("octo/app");
        service.unsubscribe("wfl_1");
        verify(github).unregister(any(), eq(Map.of("access_token", "gho_1")));
        assertTrue(db.isEmpty());
    }

    // ---- deliveries ----

    private static String sign(String secret, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
    }

    @Test
    void aSignedDeliveryStartsARunWithTheEventsData() throws Exception {
        subscribe("octo/app");
        TriggerSubscription s = db.values().iterator().next();
        String secret = cipher.decrypt(s.getSecret()).get("secret");
        byte[] body = "{\"action\":\"opened\",\"issue\":{\"number\":5}}".getBytes(StandardCharsets.UTF_8);
        when(github.toTriggerBody(eq(GitHubTriggers.NEW_ISSUE), eq("issues"), any())).thenReturn(Optional.of(Map.of("number", 5)));

        assertEquals(TriggerService.Outcome.STARTED, service.onGitHubDelivery(s.getId(), sign(secret, body), "issues", "d-1", body));
        verify(runs).start("wfl_1", Map.of("number", 5));
        assertNotNull(s.getLastEventAt());

        assertEquals(TriggerService.Outcome.DUPLICATE, service.onGitHubDelivery(s.getId(), sign(secret, body), "issues", "d-1", body),
                "GitHub redelivering the same event starts nothing");
        verify(runs, times(1)).start(any(), any());
    }

    @Test
    void twoWorkflowsOnOneRepositoryEachStartFromTheSameEvent() throws Exception {
        // GitHub sends one event to every hook with the same delivery id.
        subscribe("octo/app");
        service.subscribe("wfl_2", "usr_1", "app_github", GitHubTriggers.NEW_ISSUE, "con_1", Map.of("repository", "octo/app"));
        byte[] body = "{\"action\":\"opened\",\"issue\":{\"number\":5}}".getBytes(StandardCharsets.UTF_8);
        when(github.toTriggerBody(eq(GitHubTriggers.NEW_ISSUE), eq("issues"), any())).thenReturn(Optional.of(Map.of("number", 5)));

        for (TriggerSubscription s : List.copyOf(db.values())) {
            String secret = cipher.decrypt(s.getSecret()).get("secret");
            assertEquals(TriggerService.Outcome.STARTED, service.onGitHubDelivery(s.getId(), sign(secret, body), "issues", "d-1", body));
        }
        verify(runs).start("wfl_1", Map.of("number", 5));
        verify(runs).start("wfl_2", Map.of("number", 5));
    }

    @Test
    void deletingTheAccountStopsItsTriggersAndSaysWhy() {
        subscribe("octo/app");
        TriggerSubscription s = db.values().iterator().next();
        when(subs.findByConnectionIdAndStatus("con_1", TriggerSubscription.STATUS_ACTIVE)).thenReturn(List.of(s));

        service.connectionRemoved("con_1");
        verify(github).unregister(same(s), eq(Map.of("access_token", "gho_1")));
        TriggerService.Status status = service.statusFor("wfl_1", "usr_1");
        assertEquals("ERROR", status.status());
        assertTrue(status.error().contains("account was removed"));
        assertNull(s.getExternalId());

        subscribe("octo/app"); // saved again with an account: listening again
        assertEquals("ACTIVE", service.statusFor("wfl_1", "usr_1").status());
    }

    @Test
    void unsignedOrWronglySignedDeliveriesAreRejected() throws Exception {
        subscribe("octo/app");
        String id = db.keySet().iterator().next();
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        assertThrows(TriggerService.InvalidDeliveryException.class, () -> service.onGitHubDelivery(id, null, "issues", "d", body));
        assertThrows(TriggerService.InvalidDeliveryException.class, () -> service.onGitHubDelivery(id, sign("guess", body), "issues", "d", body));
        assertThrows(NotFoundException.class, () -> service.onGitHubDelivery("tsub_gone", "sha256=x", "issues", "d", body));
        verifyNoInteractions(runs);
    }

    @Test
    void otherEventsAndPingsStartNothingAndAFailedStartCanBeRedelivered() throws Exception {
        subscribe("octo/app");
        TriggerSubscription s = db.values().iterator().next();
        String secret = cipher.decrypt(s.getSecret()).get("secret");
        byte[] body = "{\"action\":\"closed\"}".getBytes(StandardCharsets.UTF_8);
        when(github.toTriggerBody(any(), any(), any())).thenReturn(Optional.empty());
        assertEquals(TriggerService.Outcome.IGNORED, service.onGitHubDelivery(s.getId(), sign(secret, body), "ping", "d-p", body));
        assertEquals(TriggerService.Outcome.IGNORED, service.onGitHubDelivery(s.getId(), sign(secret, body), "issues", "d-2", body));

        when(github.toTriggerBody(any(), any(), any())).thenReturn(Optional.of(Map.of("number", 6)));
        when(runs.start(any(), any())).thenThrow(new IllegalStateException("pod-webhooks down"));
        assertThrows(IllegalStateException.class, () -> service.onGitHubDelivery(s.getId(), sign(secret, body), "issues", "d-3", body));
        assertFalse(seenDeliveries.contains("github:d-3"), "forgotten, so GitHub's retry can start it");
    }

    // ---- Slack events ----

    private static String slackSign(String secret, long ts, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update(("v0:" + ts + ":").getBytes(StandardCharsets.UTF_8));
        return "v0=" + HexFormat.of().formatHex(mac.doFinal(body));
    }

    // ---- Notion ----

    private TriggerSubscription notionSubscription(String id, String bot) {
        TriggerSubscription s = new TriggerSubscription();
        s.setId(id);
        s.setWorkflowId("wfl_" + id);
        s.setUserId("usr_1");
        s.setAppId("app_notion");
        s.setTriggerId(NotionTriggers.NEW_PAGE);
        s.setConnectionId("con_" + id);
        s.setStatus(TriggerSubscription.STATUS_ACTIVE);
        s.setRoutingKey(bot);
        db.put(id, s);
        return s;
    }

    private static String notionSign(String secret, byte[] body) throws Exception {
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + java.util.HexFormat.of().formatHex(mac.doFinal(body));
    }

    private static byte[] notionEvent(String id, String authorId, String authorType, String... bots) {
        StringBuilder accessible = new StringBuilder();
        for (String b : bots) accessible.append(accessible.isEmpty() ? "" : ",").append("{\"id\":\"").append(b).append("\",\"type\":\"bot\"}");
        return ("{\"id\":\"" + id + "\",\"type\":\"page.created\",\"entity\":{\"id\":\"p1\",\"type\":\"page\"},"
                + "\"authors\":[{\"id\":\"" + authorId + "\",\"type\":\"" + authorType + "\"}],\"accessible_by\":[" + accessible + "]}")
                .getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void aSignedNotionEventStartsARunForEachWorkflowWhoseAccountCanSeeThePage() throws Exception {
        TriggerSubscription mine = notionSubscription("tsub_n1", "bot-a");
        notionSubscription("tsub_n2", "bot-other");
        when(subs.findByAppIdAndRoutingKeyAndStatus(eq("app_notion"), any(), eq(TriggerSubscription.STATUS_ACTIVE)))
                .thenAnswer(inv -> db.values().stream().filter(s -> inv.getArgument(1).equals(s.getRoutingKey())).toList());
        when(tokens.getValidCredentials("con_tsub_n1")).thenReturn(Map.of("access_token", "ntn_1"));
        when(notion.toTriggerBody(same(mine), any(), eq(Map.of("access_token", "ntn_1")))).thenReturn(Optional.of(Map.of("title", "Plan")));
        byte[] body = notionEvent("ev1", "user-1", "person", "bot-a");

        assertEquals(TriggerService.Outcome.STARTED, service.onNotionEvent(notionSign("notion-secret", body), body));
        verify(runs).start("wfl_tsub_n1", Map.of("title", "Plan"));
        assertEquals(TriggerService.Outcome.DUPLICATE, service.onNotionEvent(notionSign("notion-secret", body), body));
        verify(runs, times(1)).start(any(), any());
    }

    @Test
    void notionEventsMadeByTheAccountsOwnBotStartNothing() throws Exception {
        notionSubscription("tsub_n1", "bot-a");
        when(subs.findByAppIdAndRoutingKeyAndStatus(eq("app_notion"), eq("bot-a"), any())).thenReturn(List.of(db.get("tsub_n1")));
        byte[] body = notionEvent("ev2", "bot-a", "bot", "bot-a");
        assertEquals(TriggerService.Outcome.IGNORED, service.onNotionEvent(notionSign("notion-secret", body), body));
        verifyNoInteractions(runs);
        verifyNoInteractions(notion);
    }

    @Test
    void notionsVerificationRequestIsOnlyLoggedAndUnsignedEventsAreRefused() throws Exception {
        byte[] verification = "{\"verification_token\":\"secret_abc\"}".getBytes(StandardCharsets.UTF_8);
        assertEquals(TriggerService.Outcome.IGNORED, service.onNotionEvent(null, verification));
        byte[] body = notionEvent("ev3", "user-1", "person", "bot-a");
        assertThrows(TriggerService.InvalidDeliveryException.class, () -> service.onNotionEvent(null, body));
        assertThrows(TriggerService.InvalidDeliveryException.class, () -> service.onNotionEvent(notionSign("guess", body), body));
        verifyNoInteractions(runs);
    }

    // ---- Razorpay ----

    private TriggerService.Status razorpaySubscribe(String workflowId, String triggerId) {
        Connection c = new Connection();
        c.setId("con_rzp");
        c.setUserId("usr_1");
        c.setAppId("app_razorpay");
        when(connections.findById("con_rzp")).thenReturn(Optional.of(c));
        when(tokens.getValidCredentials("con_rzp")).thenReturn(Map.of("keyId", "rzp_test_AbCd1234", "keySecret", "s"));
        return service.subscribe(workflowId, "usr_1", "app_razorpay", triggerId, "con_rzp", Map.of());
    }

    private static String razorpaySign(String secret, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return java.util.HexFormat.of().formatHex(mac.doFinal(body));
    }

    private static byte[] captured(long createdAtSeconds) {
        return ("{\"entity\":\"event\",\"event\":\"payment.captured\",\"payload\":{\"payment\":{\"entity\":"
                + "{\"id\":\"pay_1\",\"amount\":50000,\"currency\":\"INR\",\"notes\":[],\"created_at\":" + createdAtSeconds + "}}},"
                + "\"created_at\":" + createdAtSeconds + "}").getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void aRazorpayWorkflowKeepsOneWebhookUrlAndSecretWhateverChanges() {
        TriggerService.Status first = razorpaySubscribe("wfl_r", RazorpayTriggers.PAYMENT_CAPTURED);
        assertEquals("ACTIVE", first.status());
        TriggerService.WebhookSetup hook = first.webhook();
        assertEquals("https://hooks.example.com/hooks/razorpay/wfl_r", hook.url());
        assertEquals("payment.captured", hook.event());
        assertEquals("test", hook.mode());
        assertEquals(48, hook.secret().length());

        TriggerService.Status changed = razorpaySubscribe("wfl_r", RazorpayTriggers.PAYMENT_LINK_PAID);
        assertEquals(hook.url(), changed.webhook().url(), "a new subscription, the same URL");
        assertEquals(hook.secret(), changed.webhook().secret());
        assertEquals("payment_link.paid", changed.webhook().event());

        service.unsubscribe("wfl_r");
        assertTrue(db.isEmpty());
        assertEquals(hook.secret(), razorpaySubscribe("wfl_r", RazorpayTriggers.PAYMENT_LINK_PAID).webhook().secret(),
                "turned off and on again");

        assertNotEquals(hook.secret(), razorpaySubscribe("wfl_other", RazorpayTriggers.PAYMENT_CAPTURED).webhook().secret());
        assertEquals(hook.secret(), service.statusFor("wfl_r", "usr_1").webhook().secret());
        assertNull(service.statusFor("wfl_r", "usr_2"), "only its owner sees the secret");
        assertNull(subscribe("octo/app").webhook(), "other apps have no webhook to add");
    }

    @Test
    void aSignedRazorpayEventStartsARunOnce() throws Exception {
        String secret = razorpaySubscribe("wfl_r", RazorpayTriggers.PAYMENT_CAPTURED).webhook().secret();
        byte[] body = captured(System.currentTimeMillis() / 1000);

        assertEquals(TriggerService.Outcome.STARTED, service.onRazorpayEvent("wfl_r", razorpaySign(secret, body), "evt_1", body));
        verify(runs).start(eq("wfl_r"), argThat(m -> m.get("id").equals("pay_1") && m.get("amount").equals(50000)));
        assertNotNull(service.statusFor("wfl_r", "usr_1").lastEventAt());
        assertEquals(TriggerService.Outcome.DUPLICATE, service.onRazorpayEvent("wfl_r", razorpaySign(secret, body), "evt_1", body),
                "Razorpay retrying the same event starts nothing");
        assertEquals(TriggerService.Outcome.DUPLICATE,
                service.onRazorpayEvent("wfl_r", razorpaySign(secret, body).toUpperCase(), "evt_1", body), "hex in any case");
        verify(runs, times(1)).start(any(), any());

        byte[] other = ("{\"event\":\"payment.failed\",\"payload\":{\"payment\":{\"entity\":{\"id\":\"pay_2\"}}},\"created_at\":"
                + System.currentTimeMillis() / 1000 + "}").getBytes(StandardCharsets.UTF_8);
        assertEquals(TriggerService.Outcome.IGNORED, service.onRazorpayEvent("wfl_r", razorpaySign(secret, other), "evt_2", other),
                "an extra event ticked in the dashboard");
    }

    @Test
    void razorpayEventsMustBeSignedWithTheWorkflowsSecretAndRecent() throws Exception {
        String secret = razorpaySubscribe("wfl_r", RazorpayTriggers.PAYMENT_CAPTURED).webhook().secret();
        byte[] body = captured(System.currentTimeMillis() / 1000);
        String otherWorkflows = razorpaySubscribe("wfl_other", RazorpayTriggers.PAYMENT_CAPTURED).webhook().secret();

        assertThrows(TriggerService.InvalidDeliveryException.class, () -> service.onRazorpayEvent("wfl_r", null, "evt_1", body));
        assertThrows(TriggerService.InvalidDeliveryException.class, () -> service.onRazorpayEvent("wfl_r", "abc", "evt_1", body));
        assertThrows(TriggerService.InvalidDeliveryException.class,
                () -> service.onRazorpayEvent("wfl_r", razorpaySign(otherWorkflows, body), "evt_1", body));

        byte[] old = captured(System.currentTimeMillis() / 1000 - 4 * 24 * 3600);
        assertEquals(TriggerService.Outcome.IGNORED, service.onRazorpayEvent("wfl_r", razorpaySign(secret, old), "evt_old", old),
                "older than Razorpay's retries: a replay");
        verifyNoInteractions(runs);
    }

    @Test
    void aLeftoverRazorpayWebhookIsAnsweredAndIgnored() throws Exception {
        byte[] body = captured(System.currentTimeMillis() / 1000);
        assertEquals(TriggerService.Outcome.IGNORED, service.onRazorpayEvent("wfl_gone", "anything", "evt_1", body));
        subscribe("octo/app"); // wfl_1, a GitHub workflow
        assertEquals(TriggerService.Outcome.IGNORED, service.onRazorpayEvent("wfl_1", "anything", "evt_1", body));
        verifyNoInteractions(runs);
    }

    @Test
    void aRazorpayEventThatCouldntStartARunIsForgottenSoItsRetryCan() throws Exception {
        String secret = razorpaySubscribe("wfl_r", RazorpayTriggers.PAYMENT_CAPTURED).webhook().secret();
        byte[] body = captured(System.currentTimeMillis() / 1000);
        doThrow(new IllegalStateException("backend down")).when(runs).start(any(), any());
        assertThrows(IllegalStateException.class, () -> service.onRazorpayEvent("wfl_r", razorpaySign(secret, body), "evt_1", body));
        assertTrue(seenDeliveries.isEmpty());

        // Without an event id header, the body itself names the event.
        doReturn("run_1").when(runs).start(any(), any());
        assertEquals(TriggerService.Outcome.STARTED, service.onRazorpayEvent("wfl_r", razorpaySign(secret, body), null, body));
        assertEquals(TriggerService.Outcome.DUPLICATE, service.onRazorpayEvent("wfl_r", razorpaySign(secret, body), null, body));
    }

    // ---- Stripe ----

    private TriggerSubscription stripeSubscription(String triggerId, String secret) {
        TriggerSubscription s = new TriggerSubscription();
        s.setId("tsub_stripe");
        s.setWorkflowId("wfl_9");
        s.setUserId("usr_1");
        s.setAppId("app_stripe");
        s.setTriggerId(triggerId);
        s.setStatus(TriggerSubscription.STATUS_ACTIVE);
        s.setSecret(cipher.encrypt(Map.of("secret", secret)));
        db.put(s.getId(), s);
        return s;
    }

    private static String stripeSign(String secret, long ts, byte[] body) throws Exception {
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((ts + ".").getBytes(StandardCharsets.UTF_8));
        return "t=" + ts + ",v1=" + java.util.HexFormat.of().formatHex(mac.doFinal(body));
    }

    @Test
    void aSignedStripePaymentStartsARunOnceWithThePaymentsData() throws Exception {
        TriggerSubscription s = stripeSubscription(StripeTriggers.NEW_PAYMENT, "whsec_1");
        byte[] body = ("{\"id\":\"evt_1\",\"type\":\"payment_intent.succeeded\",\"livemode\":false,\"data\":{\"object\":"
                + "{\"id\":\"pi_1\",\"amount\":2000,\"amount_received\":2000,\"currency\":\"usd\",\"customer\":\"cus_1\","
                + "\"receipt_email\":\"ada@example.com\",\"latest_charge\":\"ch_1\",\"metadata\":{\"order\":\"42\"},\"created\":1700000000}}}")
                .getBytes(StandardCharsets.UTF_8);
        long now = System.currentTimeMillis() / 1000;

        assertEquals(TriggerService.Outcome.STARTED, service.onStripeEvent(s.getId(), stripeSign("whsec_1", now, body), body));
        verify(runs).start(eq("wfl_9"), argThat(m -> m.get("id").equals("pi_1") && m.get("amount").equals(2000)
                && m.get("customerId").equals("cus_1") && m.get("email").equals("ada@example.com") && m.get("chargeId").equals("ch_1")
                && m.get("createdAt").equals("2023-11-14T22:13:20Z") && ((Map<?, ?>) m.get("metadata")).get("order").equals("42")));
        assertEquals(TriggerService.Outcome.DUPLICATE, service.onStripeEvent(s.getId(), stripeSign("whsec_1", now, body), body),
                "Stripe retrying the same event starts nothing");
        verify(runs, times(1)).start(any(), any());

        byte[] other = "{\"id\":\"evt_2\",\"type\":\"customer.created\",\"data\":{\"object\":{\"id\":\"cus_2\"}}}".getBytes(StandardCharsets.UTF_8);
        assertEquals(TriggerService.Outcome.IGNORED, service.onStripeEvent(s.getId(), stripeSign("whsec_1", now, other), other));
    }

    @Test
    void stripeSignaturesMustMatchAndBeRecent() throws Exception {
        byte[] body = "{\"id\":\"evt_1\"}".getBytes(StandardCharsets.UTF_8);
        long now = System.currentTimeMillis();
        long ts = now / 1000;
        assertTrue(TriggerService.validStripeSignature("whsec_1", body, stripeSign("whsec_1", ts, body), now));
        // While a secret is being rolled Stripe sends one v1 per secret; any may match.
        String two = "t=" + ts + ",v1=" + "0".repeat(64) + "," + stripeSign("whsec_1", ts, body).split(",")[1];
        assertTrue(TriggerService.validStripeSignature("whsec_1", body, two, now));
        assertFalse(TriggerService.validStripeSignature("whsec_1", body, stripeSign("whsec_other", ts, body), now));
        assertFalse(TriggerService.validStripeSignature("whsec_1", body, stripeSign("whsec_1", ts - 600, body), now), "too old");
        assertFalse(TriggerService.validStripeSignature("whsec_1", body, null, now));
        assertFalse(TriggerService.validStripeSignature("whsec_1", body, "v1=abc", now), "no timestamp");

        TriggerSubscription s = stripeSubscription(StripeTriggers.NEW_CUSTOMER, "whsec_1");
        assertThrows(TriggerService.InvalidDeliveryException.class, () -> service.onStripeEvent(s.getId(), stripeSign("guess", ts, body), body));
        verifyNoInteractions(runs);
    }

    private TriggerSubscription slackSubscription(String id, String workflowId, String connectionId, String team, String via) {
        TriggerSubscription s = new TriggerSubscription();
        s.setId(id);
        s.setWorkflowId(workflowId);
        s.setUserId("usr_1");
        s.setAppId("app_slack");
        s.setTriggerId(SlackTriggers.NEW_MENTION);
        s.setConnectionId(connectionId);
        s.setStatus(TriggerSubscription.STATUS_ACTIVE);
        s.setRoutingKey(team);
        s.setMeta(Map.of("via", via));
        db.put(id, s);
        return s;
    }

    private TriggerService.SlackResult slackEvent(String connectionId, String secret, String payload) throws Exception {
        long ts = System.currentTimeMillis() / 1000;
        byte[] body = payload.getBytes(StandardCharsets.UTF_8);
        return service.onSlackEvent(connectionId, String.valueOf(ts), slackSign(secret, ts, body), body);
    }

    private static final String MENTION = "{\"type\":\"event_callback\",\"team_id\":\"T1\",\"event_id\":\"Ev1\","
            + "\"event\":{\"type\":\"app_mention\",\"text\":\"hi\"}}";

    @BeforeEach
    void slackSubscriptions() {
        when(subs.findByAppIdAndRoutingKeyAndStatus(eq("app_slack"), any(), eq("ACTIVE"))).thenAnswer(inv -> db.values().stream()
                .filter(s -> s.getAppId().equals("app_slack") && inv.getArgument(1).equals(s.getRoutingKey())).toList());
        when(subs.findByConnectionIdAndStatus(any(), eq("ACTIVE"))).thenAnswer(inv -> db.values().stream()
                .filter(s -> inv.getArgument(0).equals(s.getConnectionId())).toList());
        when(slack.toTriggerBody(any(), any())).thenReturn(Optional.of(Map.of("text", "hi")));
    }

    @Test
    void slacksUrlCheckGetsItsChallengeBack() throws Exception {
        TriggerService.SlackResult r = slackEvent(null, SLACK_SERVER_SECRET, "{\"type\":\"url_verification\",\"challenge\":\"abc\"}");
        assertEquals("abc", r.challenge());
        assertThrows(TriggerService.InvalidDeliveryException.class,
                () -> slackEvent(null, "guess", "{\"type\":\"url_verification\",\"challenge\":\"abc\"}"));
    }

    @Test
    void anEventForTheServersAppStartsEveryMatchingWorkflowInThatWorkspaceOnce() throws Exception {
        slackSubscription("tsub_a", "wfl_a", "con_a", "T1", "server");
        slackSubscription("tsub_b", "wfl_b", "con_b", "T1", "server");
        slackSubscription("tsub_other", "wfl_other", "con_c", "T2", "server");
        slackSubscription("tsub_own", "wfl_own", "con_d", "T1", "own");

        assertEquals(TriggerService.Outcome.STARTED, slackEvent(null, SLACK_SERVER_SECRET, MENTION).outcome());
        verify(runs).start("wfl_a", Map.of("text", "hi"));
        verify(runs).start("wfl_b", Map.of("text", "hi"));
        verify(runs, times(2)).start(any(), any());

        assertEquals(TriggerService.Outcome.DUPLICATE, slackEvent(null, SLACK_SERVER_SECRET, MENTION).outcome(),
                "Slack retrying the event starts nothing again");
        verify(runs, times(2)).start(any(), any());
    }

    @Test
    void anEventForAUsersOwnAppIsCheckedWithTheConnectionsSigningSecret() throws Exception {
        Connection own = new Connection();
        own.setId("con_own");
        own.setAppId("app_slack");
        own.setAuthType(Connection.AUTH_TOKEN);
        own.setCredentials(cipher.encrypt(Map.of("token", "xoxb-own", "signingSecret", "own-secret")));
        when(connections.findById("con_own")).thenReturn(Optional.of(own));
        slackSubscription("tsub_own", "wfl_own", "con_own", "T1", "own");

        assertThrows(TriggerService.InvalidDeliveryException.class, () -> slackEvent("con_own", SLACK_SERVER_SECRET, MENTION));
        assertEquals(TriggerService.Outcome.STARTED, slackEvent("con_own", "own-secret", MENTION).outcome());
        verify(runs).start("wfl_own", Map.of("text", "hi"));
        assertThrows(NotFoundException.class, () -> slackEvent("con_1", "own-secret", MENTION), "not a Slack connection");
    }

    @Test
    void ifOneWorkflowCantStartSlackRetriesAndOnlyThatOneStartsAgain() throws Exception {
        slackSubscription("tsub_a", "wfl_a", "con_a", "T1", "server");
        slackSubscription("tsub_b", "wfl_b", "con_b", "T1", "server");
        when(runs.start(eq("wfl_b"), any())).thenThrow(new IllegalStateException("pod-webhooks down")).thenReturn("exn_1");

        assertThrows(IllegalStateException.class, () -> slackEvent(null, SLACK_SERVER_SECRET, MENTION));
        assertEquals(TriggerService.Outcome.STARTED, slackEvent(null, SLACK_SERVER_SECRET, MENTION).outcome());
        verify(runs, times(1)).start(eq("wfl_a"), any());
        verify(runs, times(2)).start(eq("wfl_b"), any());
    }
}

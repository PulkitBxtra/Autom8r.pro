package com.bxtralabs.pod.connector.triggers;

import com.bxtralabs.pod.connector.common.NotFoundException;
import com.bxtralabs.pod.connector.internal.InternalAuth;
import com.bxtralabs.pod.connector.security.UserAuth;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
public class TriggerController {

    private final TriggerService triggers;
    private final InternalAuth internalAuth;
    private final UserAuth userAuth;

    public TriggerController(TriggerService triggers, InternalAuth internalAuth, UserAuth userAuth) {
        this.triggers = triggers;
        this.internalAuth = internalAuth;
        this.userAuth = userAuth;
    }

    public record SubscribeRequest(@NotBlank String userId, @NotBlank String appId, @NotBlank String triggerId,
                                   String connectionId, Map<String, Object> config) {
    }

    // pod-backend: the workflow was turned on, or saved again while on.
    @PutMapping("/internal/triggers/{workflowId}")
    public ResponseEntity<TriggerService.Status> subscribe(@RequestHeader(value = InternalAuth.HEADER, required = false) String token,
                                                           @PathVariable String workflowId,
                                                           @Valid @RequestBody SubscribeRequest r) {
        internalAuth.require(token);
        TriggerService.Status status = triggers.subscribe(workflowId, r.userId(), r.appId(), r.triggerId(), r.connectionId(), r.config());
        return status == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(status);
    }

    // pod-backend: the workflow was turned off.
    @DeleteMapping("/internal/triggers/{workflowId}")
    public ResponseEntity<Void> unsubscribe(@RequestHeader(value = InternalAuth.HEADER, required = false) String token,
                                            @PathVariable String workflowId) {
        internalAuth.require(token);
        triggers.unsubscribe(workflowId);
        return ResponseEntity.noContent().build();
    }

    // The UI: is the workflow's trigger listening, and if not, why.
    @GetMapping("/triggers/{workflowId}")
    public ResponseEntity<TriggerService.Status> status(@RequestHeader("Authorization") String authorization,
                                                        @PathVariable String workflowId) {
        TriggerService.Status status = triggers.statusFor(workflowId, userAuth.requireUserId(authorization));
        return status == null ? ResponseEntity.noContent().build() : ResponseEntity.ok(status);
    }

    // GitHub's webhook deliveries. Public: authenticated by the signature, not a login.
    @PostMapping("/hooks/github/{subscriptionId}")
    public ResponseEntity<Map<String, String>> github(@PathVariable String subscriptionId,
                                                      @RequestHeader(value = "X-Hub-Signature-256", required = false) String signature,
                                                      @RequestHeader(value = "X-GitHub-Event", required = false) String event,
                                                      @RequestHeader(value = "X-GitHub-Delivery", required = false) String delivery,
                                                      @RequestBody byte[] body) {
        try {
            TriggerService.Outcome outcome = triggers.onGitHubDelivery(subscriptionId, signature, event, delivery, body);
            return ResponseEntity.ok(Map.of("result", outcome.name().toLowerCase()));
        } catch (TriggerService.InvalidDeliveryException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", e.getMessage()));
        }
    }

    // Stripe's webhook events. Public: authenticated by the signature.
    @PostMapping("/hooks/stripe/{subscriptionId}")
    public ResponseEntity<Map<String, String>> stripe(@PathVariable String subscriptionId,
                                                      @RequestHeader(value = "Stripe-Signature", required = false) String signature,
                                                      @RequestBody byte[] body) {
        try {
            TriggerService.Outcome outcome = triggers.onStripeEvent(subscriptionId, signature, body);
            return ResponseEntity.ok(Map.of("result", outcome.name().toLowerCase()));
        } catch (TriggerService.InvalidDeliveryException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", e.getMessage()));
        }
    }

    // Razorpay's webhook events for a workflow (a webhook the user added in the dashboard). Public:
    // authenticated by the signature.
    @PostMapping("/hooks/razorpay/{workflowId}")
    public ResponseEntity<Map<String, String>> razorpay(@PathVariable String workflowId,
                                                        @RequestHeader(value = "X-Razorpay-Signature", required = false) String signature,
                                                        @RequestHeader(value = "X-Razorpay-Event-Id", required = false) String eventId,
                                                        @RequestBody byte[] body) {
        try {
            TriggerService.Outcome outcome = triggers.onRazorpayEvent(workflowId, signature, eventId, body);
            return ResponseEntity.ok(Map.of("result", outcome.name().toLowerCase()));
        } catch (TriggerService.InvalidDeliveryException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", e.getMessage()));
        }
    }

    // Notion's webhook events for this server's Notion integration. Public: authenticated by the
    // signature (except the one-time verification request, which only gets logged).
    @PostMapping("/hooks/notion")
    public ResponseEntity<Map<String, String>> notion(@RequestHeader(value = "X-Notion-Signature", required = false) String signature,
                                                      @RequestBody byte[] body) {
        try {
            TriggerService.Outcome outcome = triggers.onNotionEvent(signature, body);
            return ResponseEntity.ok(Map.of("result", outcome.name().toLowerCase()));
        } catch (TriggerService.InvalidDeliveryException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", e.getMessage()));
        }
    }

    // Trello checks a webhook's address with a HEAD request before creating it.
    @RequestMapping(value = "/hooks/trello/{subscriptionId}", method = RequestMethod.HEAD)
    public ResponseEntity<Void> trelloCheck(@PathVariable String subscriptionId) {
        return ResponseEntity.ok().build();
    }

    // Trello's webhook deliveries. Public: authenticated by the signature. A trigger that no longer
    // exists answers 410 Gone, which makes Trello delete its webhook.
    @PostMapping("/hooks/trello/{subscriptionId}")
    public ResponseEntity<Map<String, String>> trello(@PathVariable String subscriptionId,
                                                      @RequestHeader(value = "X-Trello-Webhook", required = false) String signature,
                                                      @RequestBody byte[] body) {
        try {
            TriggerService.Outcome outcome = triggers.onTrelloDelivery(subscriptionId, signature, body);
            return ResponseEntity.ok(Map.of("result", outcome.name().toLowerCase()));
        } catch (NotFoundException e) {
            return ResponseEntity.status(HttpStatus.GONE).body(Map.of("error", e.getMessage()));
        } catch (TriggerService.InvalidDeliveryException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", e.getMessage()));
        }
    }

    // Slack Events API requests for this server's Slack app (its Event Subscriptions Request URL).
    // Public: authenticated by the signature.
    @PostMapping("/hooks/slack")
    public ResponseEntity<Map<String, String>> slack(@RequestHeader(value = "X-Slack-Request-Timestamp", required = false) String timestamp,
                                                     @RequestHeader(value = "X-Slack-Signature", required = false) String signature,
                                                     @RequestBody byte[] body) {
        return slackEvent(null, timestamp, signature, body);
    }

    // Slack Events API requests for a connection made with the user's own Slack app's bot token.
    @PostMapping("/hooks/slack/connections/{connectionId}")
    public ResponseEntity<Map<String, String>> slackOwnApp(@PathVariable String connectionId,
                                                           @RequestHeader(value = "X-Slack-Request-Timestamp", required = false) String timestamp,
                                                           @RequestHeader(value = "X-Slack-Signature", required = false) String signature,
                                                           @RequestBody byte[] body) {
        return slackEvent(connectionId, timestamp, signature, body);
    }

    private ResponseEntity<Map<String, String>> slackEvent(String connectionId, String timestamp, String signature, byte[] body) {
        try {
            TriggerService.SlackResult result = triggers.onSlackEvent(connectionId, timestamp, signature, body);
            // The URL check wants the challenge echoed back.
            return ResponseEntity.ok(result.challenge() != null
                    ? Map.of("challenge", result.challenge())
                    : Map.of("result", result.outcome().name().toLowerCase()));
        } catch (TriggerService.InvalidDeliveryException e) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", e.getMessage()));
        }
    }
}

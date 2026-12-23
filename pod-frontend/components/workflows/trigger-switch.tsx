"use client";

import { useCallback, useEffect, useState } from "react";
import { Check, Copy, Radio } from "lucide-react";
import { cn } from "@/lib/utils";
import { useAuth } from "@/lib/auth-context";
import { ApiError } from "@/lib/api/client";
import { getTriggerStatus, setWorkflowActive } from "@/lib/api/workflows";
import { useOptionFor } from "@/components/workflows/canvas/options-field";
import type { GraphNode, TriggerStatus, WebhookSetup, Workflow } from "@/lib/types";

// On/off for a workflow whose trigger is an app event (a new GitHub issue...). While on, the
// trigger is registered with the app and each event starts a run. Webhook-triggered workflows
// don't show this: their URL always works.
export function TriggerSwitch({
  workflow,
  trigger,
  onChange,
}: {
  workflow: Workflow;
  trigger: GraphNode;
  onChange: (workflow: Workflow) => void;
}) {
  const { token } = useAuth();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [status, setStatus] = useState<TriggerStatus | null>(null);
  const active = !!workflow.active;

  const loadStatus = useCallback(() => {
    if (!token || !active) return;
    getTriggerStatus(workflow.id, token).then(setStatus).catch(() => setStatus(null));
  }, [token, active, workflow.id]);

  useEffect(() => {
    loadStatus();
  }, [loadStatus]);

  async function toggle() {
    if (!token) return;
    setBusy(true);
    setError(null);
    try {
      onChange(await setWorkflowActive(workflow.id, !active, token));
    } catch (err) {
      setError(err instanceof ApiError ? err.message : "Couldn't change it. Try again.");
    } finally {
      setBusy(false);
    }
  }

  // A channel picked from the list is saved as its id; name it.
  const channel = useOptionFor(trigger.connectionId, "slack.channels",
    trigger.appName === "Slack" && typeof trigger.parameters?.channel === "string" ? trigger.parameters.channel : "");
  const what = describe(trigger, channel?.label);
  return (
    <div className="mt-3 border-t border-border pt-3">
      <div className="flex items-center gap-3">
        <button
          type="button"
          role="switch"
          aria-checked={active}
          aria-label={active ? "Turn the workflow off" : "Turn the workflow on"}
          disabled={busy}
          onClick={toggle}
          className={cn(
            "relative h-6 w-11 shrink-0 rounded-full transition-colors disabled:opacity-60",
            active ? "bg-lemon" : "bg-white/15"
          )}
        >
          <span
            className={cn(
              "absolute top-0.5 size-5 rounded-full transition-all",
              active ? "left-[22px] bg-black" : "left-0.5 bg-white"
            )}
          />
        </button>
        <div className="min-w-0 text-xs">
          <p className="font-semibold">{busy ? (active ? "Turning off…" : "Turning on…") : active ? "On" : "Off"}</p>
          <p className="truncate text-text-muted">
            {active ? `Listening for ${what}` : `Turn on to run on ${what}`}
          </p>
        </div>
      </div>
      {active && status && (
        <p className={cn("mt-2 flex items-center gap-1.5 text-xs", status.status === "ACTIVE" ? "text-text-muted" : "text-red-400")}>
          <Radio className="size-3 shrink-0" />
          {status.status === "ACTIVE"
            ? status.lastEventAt
              ? `Last event ${new Date(status.lastEventAt).toLocaleString()}`
              : "No events yet"
            : status.error}
        </p>
      )}
      {active && status?.eventsUrl && <EventsUrl url={status.eventsUrl} />}
      {active && status?.webhook && <RazorpayWebhook webhook={status.webhook} received={!!status.lastEventAt} />}
      {error && <p className="mt-2 text-xs text-red-400">{error}</p>}
    </div>
  );
}

// A connection to the user's own Slack app: Slack sends that app's events wherever its Event
// Subscriptions point, so they need to point here.
function EventsUrl({ url }: { url: string }) {
  return (
    <div className="mt-2 text-xs text-text-muted">
      <p>In your Slack app → Event Subscriptions, set the Request URL to:</p>
      <CopyField value={url} label="Request URL" />
    </div>
  );
}

// Razorpay webhooks are added by hand: what to paste into the dashboard. The URL and secret stay
// the same for this workflow, so it's done once. Folded away once events arrive.
function RazorpayWebhook({ webhook, received }: { webhook: WebhookSetup; received: boolean }) {
  // Open until events arrive, unless the user opened or hid it.
  const [chosen, setOpen] = useState<boolean | null>(null);
  const open = chosen ?? !received;

  if (!open) {
    return (
      <button
        type="button"
        onClick={() => setOpen(true)}
        className="mt-2 text-xs text-text-muted underline-offset-2 hover:text-text hover:underline"
      >
        Show the Razorpay webhook
      </button>
    );
  }
  return (
    <div className="mt-2 space-y-1.5 text-xs text-text-muted">
      <p>
        {received ? "This workflow's webhook" : "Add a webhook so Razorpay sends this workflow its events"}: Razorpay
        Dashboard → Account &amp; Settings → Webhooks → Add New Webhook
        {webhook.mode && (
          <>
            , in <span className="font-semibold text-text">{webhook.mode} mode</span> (the same as this account&apos;s key)
          </>
        )}
        .
      </p>
      <div>
        <p>Webhook URL</p>
        <CopyField value={webhook.url} label="Webhook URL" />
      </div>
      <div>
        <p>Secret</p>
        <CopyField value={webhook.secret} label="Secret" />
      </div>
      <div>
        <p>Active events: tick only</p>
        <CopyField value={webhook.event} label="Event name" />
      </div>
      {received && (
        <button
          type="button"
          onClick={() => setOpen(false)}
          className="underline-offset-2 hover:text-text hover:underline"
        >
          Hide
        </button>
      )}
    </div>
  );
}

function CopyField({ value, label }: { value: string; label: string }) {
  const [copied, setCopied] = useState(false);

  async function copy() {
    try {
      await navigator.clipboard.writeText(value);
      setCopied(true);
      setTimeout(() => setCopied(false), 1500);
    } catch {
      // Clipboard blocked: the value is selectable, so it can be copied by hand.
    }
  }

  return (
    <div className="mt-1 flex items-center gap-1.5">
      <code className="min-w-0 flex-1 truncate rounded bg-white/5 px-1.5 py-1 font-mono select-all">{value}</code>
      <button
        type="button"
        onClick={copy}
        aria-label={`Copy the ${label}`}
        className="flex size-6 shrink-0 items-center justify-center rounded text-text-muted transition-colors hover:bg-white/10 hover:text-text"
      >
        {copied ? <Check className="size-3.5" /> : <Copy className="size-3.5" />}
      </button>
    </div>
  );
}

// "“New Issue” in octo/app", "“New Message in Channel” in #support"
// channelLabel: the channel's name ("#support") when the setting holds its id.
function describe(trigger: GraphNode, channelLabel?: string) {
  const p = trigger.parameters ?? {};
  const where =
    typeof p.repository === "string" && p.repository
      ? ` in ${p.repository}`
      : channelLabel
        ? ` in ${channelLabel}`
        : typeof p.channel === "string" && p.channel
          ? /^[CG][A-Z0-9]{6,}$/.test(p.channel)
            ? " in the chosen channel"
            : ` in #${p.channel.replace(/^#/, "")}`
          : "";
  return `“${trigger.name ?? "its trigger"}”${where}`;
}

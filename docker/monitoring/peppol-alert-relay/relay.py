"""Send grouped Peppol import and send alerts to Discord with a redacted Loki preview."""

import hmac
import json
import logging
import os
import re
import time
from dataclasses import dataclass
from datetime import UTC, datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.error import HTTPError
from urllib.parse import urlencode, urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

IMPORT_ALERT = "Peppol invoice import failures"
SEND_ALERT = "Peppol invoice send failures"
MARKERS = {IMPORT_ALERT: "PEPPOL_IMPORT_FAILED", SEND_ALERT: "PEPPOL_OUTBOUND_FAILED"}
REASON = re.compile(r"(?:^| - )(PEPPOL_IMPORT_FAILED|PEPPOL_OUTBOUND_FAILED) document=\S+ reason=([A-Za-z0-9_]+)(?:[; ]|$)")
REASONS = {
    "response_too_large": "Response exceeded the configured size limit",
    "inbox_poll_failed": "Could not fetch the provider inbox",
    "ReadTimeoutException": "Access point timed out",
    "ConnectTimeoutException": "Connection to the access point timed out",
    "ConnectException": "Connection to the access point failed",
    "StreamConstraintsException": "Access point response exceeded a JSON parsing limit",
    "UblException": "Could not read the invoice XML",
    "PSQLException": "Database error while importing the invoice",
    "UncheckedIOException": "I/O error while importing the invoice",
    "sender_not_registered": "Sender is not registered at the access point",
    "access_point_unavailable": "The configured access point is unavailable",
    "provider_rejected": "The access point rejected the invoice submission",
    "authorization_retry": "Send authorization failed; a retry is scheduled",
    "authorization_failed": "Send authorization failed; retry limit reached",
    "send_attempt_failed": "Send attempt failed without a confirmed outcome",
    "send_deferred": "Access point did not confirm submission; a retry is scheduled",
    "delivery_rejected": "The access point reported a failed delivery",
    "delivery_status_unavailable": "Could not check delivery status; outcome is unconfirmed",
}
LIMIT = 5
WINDOW_MS = 15 * 60 * 1000
TIMEOUT = 8
MAX_BODY = 256 * 1024
LOG = logging.getLogger(__name__)


class NoRedirects(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


HTTP = build_opener(NoRedirects())


def open_request(request):
    try:
        return HTTP.open(request, timeout=TIMEOUT)
    except HTTPError as error:
        error.close()
        raise


def log_query(marker):
    return '{source="proxy"} |= "' + marker + '"'


def describe_reason(code):
    http_status = re.fullmatch(r"http_([45][0-9]{2})", code)
    if http_status:
        return f"Access point returned HTTP {http_status[1]}"
    return REASONS.get(code, "Invoice processing failed")


def explore_url(grafana_url, query, start_ms, end_ms):
    datasource = {"type": "loki", "uid": "loki"}
    panes = {"inbox": {
        "datasource": datasource["uid"],
        "queries": [{"refId": "A", "expr": query, "datasource": datasource, "queryType": "range"}],
        "range": {"from": str(start_ms), "to": str(end_ms)},
    }}
    params = urlencode({"schemaVersion": 1, "panes": json.dumps(panes, separators=(",", ":")), "orgId": 1})
    return grafana_url.rstrip("/") + "/explore?" + params


@dataclass(frozen=True)
class Relay:
    token: str
    discord_url: str
    grafana_url: str
    loki_url: str = "http://loki:3100"

    def entries(self, marker, start_ms, end_ms):
        start_ns, end_ns = start_ms * 1_000_000, end_ms * 1_000_000
        params = urlencode({"query": log_query(marker), "start": start_ns, "end": end_ns,
                            "direction": "backward", "limit": LIMIT})
        request = Request(self.loki_url + "/loki/api/v1/query_range?" + params, headers={"X-Scope-OrgID": "1"})
        with open_request(request) as response:
            body = response.read(MAX_BODY + 1)
        if len(body) > MAX_BODY:
            raise ValueError("Loki preview exceeds response limit")
        result = json.loads(body)
        if result["status"] != "success" or result["data"]["resultType"] != "streams":
            raise ValueError("Unexpected Loki response")
        entries = []
        for stream in result["data"]["result"]:
            for timestamp, line in stream["values"]:
                timestamp = int(timestamp)
                match = REASON.search(line)
                if match and match[1] == marker and start_ns <= timestamp <= end_ns:
                    # No document identifiers, free-form messages or Loki labels leave the relay.
                    entries.append((timestamp, describe_reason(match[2])))
        return sorted(entries, reverse=True)[:LIMIT]

    def notify(self, alert_name, end_ms):
        marker = MARKERS[alert_name]
        start_ms = end_ms - WINDOW_MS
        link = explore_url(self.grafana_url, log_query(marker), start_ms, end_ms)
        lines = [f"**{alert_name}**", f"[Open in Grafana Explore]({link})", "",
                 "Latest failures (15-minute window; document IDs omitted):"]
        try:
            entries = self.entries(marker, start_ms, end_ms)
        except (OSError, ValueError, KeyError, TypeError) as error:
            LOG.warning("Loki preview unavailable (%s)", type(error).__name__)
            lines.append("Log preview unavailable. Check Grafana Explore.")
        else:
            for timestamp, reason in entries:
                utc = datetime.fromtimestamp(timestamp // 1_000_000_000, UTC)
                lines.append(f"- {utc:%Y-%m-%d %H:%M:%S} UTC — {reason}")
            if not entries:
                lines.append("No matching log entries found in this window.")
        data = json.dumps({"content": "\n".join(lines), "allowed_mentions": {"parse": []}}).encode()
        request = Request(self.discord_url, data=data, headers={
            "Content-Type": "application/json", "User-Agent": "DiscordBot (https://letspeppol.org, 1.0)",
        })
        with open_request(request):
            pass


def webhook_handler(relay):
    class Handler(BaseHTTPRequestHandler):
        timeout = TIMEOUT

        def do_POST(self):
            if self.path != "/peppol-failure":
                self.reply(404)
                return
            if not relay.token or not relay.discord_url:
                self.reply(503)
                return
            authorization = self.headers.get("Authorization", "").encode()
            if not hmac.compare_digest(authorization, f"Bearer {relay.token}".encode()):
                self.reply(401)
                return
            try:
                length = int(self.headers.get("Content-Length", 0))
                if not 0 < length <= MAX_BODY:
                    self.reply(400)
                    return
                alert = json.loads(self.rfile.read(length))
                if not isinstance(alert, dict) or not isinstance(alert.get("commonLabels"), dict):
                    self.reply(400)
                    return
            except (OSError, ValueError):
                self.reply(400)
                return
            alert_name = alert["commonLabels"].get("alertname")
            if alert.get("status") == "firing" and isinstance(alert_name, str) and alert_name in MARKERS:
                try:
                    relay.notify(alert_name, time.time_ns() // 1_000_000)
                except OSError as error:
                    LOG.error("Discord delivery failed (%s)", type(error).__name__)
                    self.reply(502)
                    return
            self.reply(204)

        def reply(self, status):
            self.send_response(status)
            self.end_headers()

        def log_message(self, *_):
            pass  # Don't put incoming headers or arbitrary request text in logs.

    return Handler


def main():
    logging.basicConfig(level=logging.INFO)
    discord_url = os.environ.get("DISCORD_WEBHOOK_URL", "")
    if discord_url:
        parsed = urlsplit(discord_url)
        if (parsed.scheme != "https" or parsed.hostname not in {"discord.com", "discordapp.com"}
                or parsed.username is not None or not parsed.path.startswith("/api/webhooks/")):
            raise SystemExit("DISCORD_WEBHOOK_URL must be an HTTPS Discord webhook URL")
    relay = Relay(os.environ.get("PEPPOL_ALERT_RELAY_TOKEN", ""), discord_url, os.environ["GRAFANA_PUBLIC_URL"])
    if not relay.token or not relay.discord_url:
        LOG.warning("Peppol alert relay disabled: set PEPPOL_ALERT_RELAY_TOKEN and DISCORD_WEBHOOK_URL")
    with ThreadingHTTPServer(("0.0.0.0", 8090), webhook_handler(relay)) as server:
        server.serve_forever()


if __name__ == "__main__":
    main()

import json
import re
import unittest
from contextlib import ExitStack, contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from threading import Thread
from unittest.mock import patch
from urllib.error import HTTPError
from urllib.parse import parse_qs, urlsplit
from urllib.request import Request, urlopen

from relay import IMPORT_ALERT, LIMIT, MARKERS, SEND_ALERT, WINDOW_MS, Relay, log_query, webhook_handler

END_MS = 1_800_000_000_000
TOKEN = "local-test-token"


@contextmanager
def running_server(handler):
    with ThreadingHTTPServer(("127.0.0.1", 0), handler) as server:
        thread = Thread(target=server.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
        thread.start()
        try:
            yield f"http://127.0.0.1:{server.server_port}"
        finally:
            server.shutdown()
            thread.join()


class RelayTest(unittest.TestCase):
    def setUp(self):
        stack = ExitStack()
        self.addCleanup(stack.close)
        stack.enter_context(patch("relay.time.time_ns", return_value=END_MS * 1_000_000))
        self.queries = []
        self.messages = []
        self.streams = []
        self.loki_status = 200
        self.discord_status = 204
        state = self

        class Stub(BaseHTTPRequestHandler):
            def do_GET(self):
                url = urlsplit(self.path)
                state.queries.append((url.path, parse_qs(url.query), self.headers.get("X-Scope-OrgID")))
                self.send_response(state.loki_status)
                self.end_headers()
                if state.loki_status == 200:
                    self.wfile.write(json.dumps({"status": "success", "data": {
                        "resultType": "streams", "result": [{"values": rows} for rows in state.streams],
                    }}).encode())

            def do_POST(self):
                state.messages.append(json.loads(self.rfile.read(int(self.headers["Content-Length"]))))
                self.send_response(state.discord_status)
                self.end_headers()

            def log_message(self, *_):
                pass

        upstream = stack.enter_context(running_server(Stub))
        relay = Relay(TOKEN, upstream + "/discord", "https://grafana.example.test:8443/", upstream)
        self.relay_url = stack.enter_context(running_server(webhook_handler(relay)))

    def send_alert(self, token=TOKEN, name=IMPORT_ALERT, status="firing"):
        payload = {"status": status, "commonLabels": {"alertname": name},
                   "message": "SOURCE_MESSAGE_MUST_NOT_LEAK @everyone"}
        request = Request(self.relay_url + "/peppol-failure", data=json.dumps(payload).encode(),
                          headers={"Authorization": f"Bearer {token}"})
        with urlopen(request, timeout=5) as response:
            return response.status

    @staticmethod
    def row(seconds_ago, reason, alert=IMPORT_ALERT):
        timestamp = (END_MS - seconds_ago * 1000) * 1_000_000
        return [str(timestamp), f"ERROR - {MARKERS[alert]} document=SECRET_DOC_ID "
                f"reason={reason}; PRIVATE_DETAILS"]

    def test_sends_five_newest_sanitized_entries_and_link_to_the_same_window(self):
        self.streams = [
            [self.row(50, "http_404"), self.row(20, "http_503"), self.row(5, "response_too_large")],
            [self.row(60, "http_401"), self.row(30, "ReadTimeoutException"), self.row(10, "Private_Reason"),
             self.row(901, "http_403"), self.row(1, "provider_rejected", SEND_ALERT),
             [str((END_MS - 1000) * 1_000_000), "unrelated raw log"]],
        ]
        self.assertEqual(self.send_alert(), 204)
        start_ms = END_MS - WINDOW_MS
        query = log_query(MARKERS[IMPORT_ALERT])
        self.assertEqual(self.queries, [("/loki/api/v1/query_range", {
            "query": [query], "start": [str(start_ms * 1_000_000)], "end": [str(END_MS * 1_000_000)],
            "direction": ["backward"], "limit": [str(LIMIT)],
        }, "1")])
        self.assertEqual(len(self.messages), 1)
        message = self.messages[0]
        content = message["content"]
        self.assertEqual(message["allowed_mentions"], {"parse": []})
        self.assertEqual([line.split(" — ", 1)[1] for line in content.splitlines() if line.startswith("- ")], [
            "Response exceeded the configured size limit", "Invoice processing failed",
            "Access point returned HTTP 503", "Access point timed out", "Access point returned HTTP 404",
        ])
        self.assertEqual(len(re.findall(r"^- \d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} UTC — ", content, re.M)), LIMIT)
        for private in ("SECRET_DOC_ID", "PRIVATE_DETAILS", "Private_Reason", "unrelated raw log",
                        "SOURCE_MESSAGE_MUST_NOT_LEAK", "@everyone", "HTTP 401", "rejected the invoice"):
            self.assertNotIn(private, content)
        link = re.search(r"\[Open in Grafana Explore\]\(([^)]+)\)", content)[1]
        url = urlsplit(link)
        self.assertEqual((url.netloc, url.path), ("grafana.example.test:8443", "/explore"))
        pane = json.loads(parse_qs(url.query)["panes"][0])["inbox"]
        self.assertEqual(pane["range"], {"from": str(start_ms), "to": str(END_MS)})
        self.assertEqual(pane["queries"][0]["expr"], query)

    def test_send_alert_only_includes_send_failures_and_links_to_send_logs(self):
        self.streams = [[self.row(2, "response_too_large"), self.row(5, "delivery_rejected", SEND_ALERT)]]
        self.assertEqual(self.send_alert(name=SEND_ALERT), 204)
        content = self.messages[0]["content"]
        self.assertIn(f"**{SEND_ALERT}**", content)
        self.assertIn("The access point reported a failed delivery", content)
        self.assertNotIn("Response exceeded", content)
        self.assertNotIn("SECRET_DOC_ID", content)
        link = re.search(r"\[Open in Grafana Explore\]\(([^)]+)\)", content)[1]
        pane = json.loads(parse_qs(urlsplit(link).query)["panes"][0])["inbox"]
        query = log_query(MARKERS[SEND_ALERT])
        self.assertEqual(pane["queries"][0]["expr"], query)
        self.assertEqual(self.queries[0][1]["query"], [query])

    def test_loki_failure_still_sends_warning_and_explore_link(self):
        self.loki_status = 503
        with self.assertLogs("relay", "WARNING"):
            self.assertEqual(self.send_alert(), 204)
        self.assertIn("Log preview unavailable", self.messages[0]["content"])
        self.assertIn("[Open in Grafana Explore]", self.messages[0]["content"])

    def test_refuses_unauthorized_requests_and_ignores_other_alerts(self):
        with self.assertRaises(HTTPError) as error:
            self.send_alert(token="wrong")
        self.assertEqual(error.exception.code, 401)
        error.exception.close()
        self.assertEqual(self.send_alert(name="Unrelated failure"), 204)
        self.assertEqual(self.send_alert(status="resolved"), 204)
        self.assertEqual(self.queries, [])
        self.assertEqual(self.messages, [])

    def test_reports_discord_failure_to_grafana(self):
        self.discord_status = 503
        with self.assertLogs("relay", "ERROR"), self.assertRaises(HTTPError) as error:
            self.send_alert()
        self.assertEqual(error.exception.code, 502)
        error.exception.close()


if __name__ == "__main__":
    unittest.main()

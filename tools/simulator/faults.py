#!/usr/bin/env python3
"""A fault-injecting HTTP proxy between the products (PL3 design; ADR 0035).

It sits on the two links where products call each other:

    processor ──► /network/… ──► network        (authorizations, reversals, clearing, reports)
    network   ──► /neobank/… ──► neobank        (authorizations, reversals, clearing, reports)

and forwards every request unchanged, unless a rule matches. Rules are set over HTTP by the
simulator (tools/simulator/simulate.py):

    PUT    /_faults/rules    [{"route": "network", "method": "POST", "path": "/acquirer/v1/authorizations",
                               "action": "drop_reply", "times": 1}]
    DELETE /_faults/rules    heal: forward everything again
    GET    /_faults/log      what was forwarded, and what was done to it

Actions:
    drop_request   never forward; close the connection (the callee never saw it)
    drop_reply     forward, then close without answering (the callee acted; the caller can't know)
    duplicate      forward twice, answer with the second reply (a retry storm, or a doubled message)
    delay          wait `ms`, then forward (slower than the caller's timeout makes it a timeout)
    error          answer `status` (default 503) without forwarding (the callee is down)

`times` is how many matching requests a rule applies to (absent: all of them), and `p` the chance
it applies to each (absent: 1). A rule matches when route and method are equal and the path starts
with `path`; a request a rule passes over by chance goes on to the next rule.

Env: UPSTREAMS ("network=http://network:8081,neobank=http://neobank:8080"), PORT (9090).
Standard library only.
"""

import json
import os
import random
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

UPSTREAMS = dict(pair.split("=", 1) for pair in
                 os.environ.get("UPSTREAMS", "network=http://network:8081,neobank=http://neobank:8080").split(","))
HOP_BY_HOP = {"connection", "keep-alive", "transfer-encoding", "te", "trailer", "upgrade", "host", "content-length"}

lock = threading.Lock()
rules = []
log = []


def take_rule(route, method, path):
    """The first rule that matches, with one use taken off it."""
    with lock:
        for rule in rules:
            if (rule.get("route") == route and rule.get("method", method) == method
                    and path.startswith(rule.get("path", "/")) and rule.get("times", 1) != 0
                    and random.random() < rule.get("p", 1)):
                if "times" in rule:
                    rule["times"] -= 1
                return dict(rule)
    return None


class Proxy(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def do_GET(self):
        self.handle_any()

    def do_POST(self):
        self.handle_any()

    def do_PUT(self):
        self.handle_any()

    def do_PATCH(self):
        self.handle_any()

    def do_DELETE(self):
        self.handle_any()

    def handle_any(self):
        body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        if self.path.startswith("/_faults/"):
            return self.admin(body)
        route, _, rest = self.path.lstrip("/").partition("/")
        if route not in UPSTREAMS:
            return self.answer(404, b'{"code":"NOT_FOUND"}')
        path = "/" + rest
        rule = take_rule(route, self.command, path)
        action = rule["action"] if rule else "forward"
        with lock:
            log.append({"at": time.time(), "route": route, "method": self.command, "path": path, "action": action})
        if action == "error":
            return self.answer(rule.get("status", 503), b'{"code":"UNAVAILABLE"}')
        if action == "drop_request":
            return self.hang_up()
        if action == "delay":
            time.sleep(rule.get("ms", 5000) / 1000)
        status, headers, reply = self.forward(route, path, body)
        if action == "duplicate":
            status, headers, reply = self.forward(route, path, body)
        if action == "drop_reply":
            return self.hang_up()
        self.answer(status, reply, headers)

    def forward(self, route, path, body):
        headers = {k: v for k, v in self.headers.items() if k.lower() not in HOP_BY_HOP}
        request = urllib.request.Request(UPSTREAMS[route] + path, data=body if body else None,
                                         method=self.command, headers=headers)
        try:
            with urllib.request.urlopen(request, timeout=120) as response:
                return response.status, response.headers.items(), response.read()
        except urllib.error.HTTPError as error:
            return error.code, error.headers.items(), error.read()
        except OSError:
            return 502, [("Content-Type", "application/json")], b'{"code":"UPSTREAM_UNREACHABLE"}'

    def admin(self, body):
        global rules
        if self.path == "/_faults/rules" and self.command == "PUT":
            with lock:
                rules = json.loads(body or b"[]")
            return self.answer(200, json.dumps(rules).encode())
        if self.path == "/_faults/rules" and self.command == "DELETE":
            with lock:
                rules = []
            return self.answer(204, b"")
        if self.path == "/_faults/log" and self.command == "GET":
            with lock:
                return self.answer(200, json.dumps(log).encode())
        if self.path == "/_faults/log" and self.command == "DELETE":
            with lock:
                log.clear()
            return self.answer(204, b"")
        if self.path == "/_faults/health":
            return self.answer(200, b'{"status":"UP"}')
        return self.answer(404, b'{"code":"NOT_FOUND"}')

    def answer(self, status, body, headers=()):
        self.send_response(status)
        sent_type = False
        for name, value in headers:
            if name.lower() not in HOP_BY_HOP:
                self.send_header(name, value)
                sent_type |= name.lower() == "content-type"
        if body and not sent_type:
            self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def hang_up(self):
        """Close the connection without a word, as a crashed peer or a dropped packet would."""
        self.close_connection = True
        try:
            self.connection.shutdown(2)
        except OSError:
            pass

    def log_message(self, *args):
        pass


if __name__ == "__main__":
    port = int(os.environ.get("PORT", "9090"))
    print(f"faults: listening on {port}, upstreams {UPSTREAMS}", flush=True)
    ThreadingHTTPServer(("0.0.0.0", port), Proxy).serve_forever()

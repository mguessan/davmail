# DavMail POP/IMAP/SMTP/CalDav/LDAP Exchange Gateway
# Licensed under GPL version 2 or later.
#
# Run on Linux with python3-gi, GTK 3, and WebKitGTK 4.1 >= 2.40:
# xvfb-run -a /usr/bin/python3 src/test/davmail/exchange/auth/test_adfs_oauth_browser.py

import http.server
import json
import os
from pathlib import Path
import subprocess
import sys
import threading
import unittest
from contextlib import contextmanager
from urllib.parse import parse_qs, urlsplit


HELPER = (Path(__file__).resolve().parents[5]
          / "src/java/davmail/exchange/auth/adfs-oauth-browser.py")
POLICY = "default-src 'self' 'unsafe-inline' 'unsafe-eval'; img-src 'self' data:"
USER = "adfs\\test-user"
PASSWORD = 'test "quotes" \\ & unicode: слон'


class AdfsFixture(http.server.BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_GET(self):
        if self.path == "/authorize":
            self.page(
                """<form method="post" action="/password">
                <input name="UserName">
                <input name="Password" type="password">
                <input name="Flow" type="hidden" value="a&amp;b">
                </form>""", "login=temporary; HttpOnly; SameSite=Lax")
        elif self.path == "/mfa":
            self.page(
                """<form method="post" action="/mfa"><input name="Mfa" value="123456"></form>
                <script>document.forms[0].submit()</script>""")
        else:
            self.server.unexpected_requests.append(self.path)
            self.send_error(404)

    def do_POST(self):
        fields = parse_qs(self.rfile.read(int(self.headers["Content-Length"])).decode("ascii"))
        self.server.posts.append((self.path, self.headers.get("Cookie"), fields))
        if self.path == "/password":
            self.send_response(303)
            self.send_header("Set-Cookie", "session=verified; HttpOnly; SameSite=Lax")
            self.send_header("Location", "/mfa")
        else:
            self.send_response(302)
            self.send_header("Location", "/callback?state=test-state&code=test-code")
        self.end_headers()

    def page(self, body, cookie=None):
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Security-Policy", POLICY)
        if cookie:
            self.send_header("Set-Cookie", cookie)
        self.end_headers()
        self.wfile.write(body.encode("utf-8"))


class NativeAdfsOAuthBrowserTest(unittest.TestCase):
    def test_password_form_and_mfa_share_session_under_adfs_csp(self):
        with http.server.ThreadingHTTPServer(("127.0.0.1", 0), AdfsFixture) as server:
            server.posts = []
            server.unexpected_requests = []
            worker = threading.Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                self.run_sign_in(f"http://127.0.0.1:{server.server_port}")
            finally:
                server.shutdown()
                worker.join()
            self.assertEqual(2, len(server.posts))
            self.assertEqual(
                ("/password", "login=temporary",
                 {"UserName": [USER], "Password": [PASSWORD], "Flow": ["a&b"],
                  "AuthMethod": ["FormsAuthentication"]}), server.posts[0])
            self.assertEqual("/mfa", server.posts[1][0])
            self.assertIn("session=verified", server.posts[1][1])
            self.assertEqual({"Mfa": ["123456"]}, server.posts[1][2])
            self.assertEqual([], server.unexpected_requests)

    @contextmanager
    def browser_protocol(self):
        with subprocess.Popen([sys.executable, "-I", str(HELPER)], stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, text=True, encoding="utf-8") as browser:
            timeout = threading.Timer(20, browser.kill)
            timeout.start()
            try:
                yield browser
            finally:
                browser.stdin.close()
                timeout.cancel()
                try:
                    self.assertEqual(0, browser.wait(timeout=5))
                except subprocess.TimeoutExpired:
                    browser.kill()
                    raise

    def reply(self, browser, **reply):
        browser.stdin.write(json.dumps(reply) + "\n")
        browser.stdin.flush()

    def run_sign_in(self, origin):
        with self.browser_protocol() as browser:
            submitted = False
            for line in browser.stdout:
                message = json.loads(line)
                event = message["event"]
                reply = {}
                if event == "ready":
                    reply = {"url": origin + "/authorize", "origin": origin,
                             "formActionPolicy": "form-action " + origin, "title": "AD FS fixture"}
                elif event == "navigation":
                    target = urlsplit(message["location"])
                    if target.path == "/callback":
                        self.assertTrue(submitted)
                        self.assertEqual("state=test-state&code=test-code", target.query)
                        break
                    reply = {"allow": True}
                elif event == "loaded":
                    reply = {"inspect": True}
                elif event == "passwordForm":
                    if message["location"].endswith("/authorize"):
                        self.assertEqual("ready", message["status"])
                        reply = {"userid": USER, "password": PASSWORD}
                    else:
                        self.assertEqual("absent", message["status"])
                elif event == "submitted":
                    self.assertEqual("submitted", message["status"])
                    submitted = True
                else:
                    self.assertEqual("committed", event)
                self.reply(browser, **reply)
            else:
                self.fail("WebKitGTK did not reach the intercepted OAuth callback")

    def test_parent_disconnect_reaps_browser_while_waiting_for_user(self):
        with self.browser_protocol() as browser:
            for line in browser.stdout:
                event = json.loads(line)["event"]
                if event == "ready":
                    self.reply(browser, url="about:blank", origin="https://example.test",
                               formActionPolicy="form-action https://example.test", title="AD FS fixture")
                elif event == "navigation":
                    self.reply(browser, allow=True)
                elif event == "loaded":
                    self.reply(browser, inspect=False)
                    break
                else:
                    self.assertEqual("committed", event)
                    self.reply(browser)
            else:
                self.fail("WebKitGTK did not finish loading")

    def test_missing_binding_and_version_exit_before_ready(self):
        for startup in ("import sys; sys.modules['gi'] = None",
                        "import gi; from unittest.mock import patch; "
                        "patch.object(gi, 'require_version', side_effect=ValueError).start()"):
            with self.subTest(startup=startup):
                result = subprocess.run([sys.executable, "-I", "-c", startup + "\n" + HELPER.read_text()],
                                        stdin=subprocess.DEVNULL, capture_output=True, timeout=5)
                self.assertEqual((0, b""), (result.returncode, result.stdout))

    def test_headless_helpers_exit_before_ready(self):
        environment = os.environ.copy()
        for variable in ("DISPLAY", "WAYLAND_DISPLAY"):
            environment.pop(variable, None)
        result = subprocess.run([sys.executable, "-I", str(HELPER)], env=environment,
                                stdin=subprocess.DEVNULL, capture_output=True, timeout=5)
        self.assertEqual((0, b""), (result.returncode, result.stdout))


if __name__ == "__main__":
    unittest.main()

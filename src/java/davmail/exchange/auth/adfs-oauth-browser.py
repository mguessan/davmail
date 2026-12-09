# DavMail POP/IMAP/SMTP/CalDav/LDAP Exchange Gateway
# Licensed under GPL version 2 or later.

import json
import sys

try:
    import gi

    gi.require_version("Gtk", "3.0")
    gi.require_version("WebKit2", "4.1")
    from gi.repository import Gio, GLib, Gtk, WebKit2
except (ImportError, ValueError):
    sys.exit(0)

# WebKit runs this constant function in the main frame's isolated script world.
# The URL and form values are GVariant arguments. The page's CSP stays in effect.
PASSWORD_FORM = """
if (window !== window.top || window.location.origin !== authOrigin
        || window.location.href !== new URL(expectedLocation).href) return 'absent';
for (const form of document.forms) {
    if (form.method !== 'post') continue;
    const user = form.elements.namedItem('UserName');
    const password = form.elements.namedItem('Password');
    if (!(user instanceof HTMLInputElement) || !(password instanceof HTMLInputElement)
            || user.name !== 'UserName' || password.name !== 'Password'
            || (user.type !== 'text' && user.type !== 'email') || password.type !== 'password'
            || user.matches(':disabled') || password.matches(':disabled')) continue;
    const action = new URL(form.action);
    if (action.origin !== authOrigin || action.username || action.password) return 'unsafe';
    if (typeof passwordValue === 'undefined') return 'ready';
    const policy = document.createElement('meta');
    policy.httpEquiv = 'Content-Security-Policy';
    policy.content = formActionPolicy;
    document.head.appendChild(policy);
    if (!form.elements.namedItem('AuthMethod')) {
        const authMethod = document.createElement('input');
        authMethod.type = 'hidden';
        authMethod.name = 'AuthMethod';
        authMethod.value = 'FormsAuthentication';
        form.appendChild(authMethod);
    }
    form.setAttribute('action', action.href);
    form.setAttribute('target', '_self');
    user.value = useridValue;
    password.value = passwordValue;
    HTMLFormElement.prototype.submit.call(form);
    return 'submitted';
}
return 'absent';
"""


class Browser:
    def __init__(self):
        self.loop = GLib.MainLoop()
        self.cancellable = Gio.Cancellable()
        self.context = WebKit2.WebContext.new_ephemeral()
        self.context.get_website_data_manager().set_tls_errors_policy(WebKit2.TLSErrorsPolicy.FAIL)
        self.context.connect("download-started", lambda context, download: download.cancel())
        self.view = WebKit2.WebView.new_with_context(self.context)
        self.view.connect("decide-policy", self.decide_policy)
        self.view.connect("load-changed", self.load_changed)
        self.view.connect("load-failed", self.load_failed)
        self.view.connect("load-failed-with-tls-errors", self.tls_failed)
        self.view.connect("web-process-terminated", lambda *_: self.stop("loadError"))
        self.view.connect("authenticate", self.authenticate)
        self.view.connect("close", lambda *_: self.stop("closed"))
        self.window = Gtk.Window()
        self.window.set_default_size(600, 600)
        self.window.add(self.view)
        self.window.connect("delete-event", lambda *_: self.stop("closed"))
        self.generation = 0
        self.finished_page = None
        self.evaluating = False

    def exchange(self, event, **fields):
        # Every request/reply is ordered on stdin/stdout. EOF means DavMail ended the sign-in.
        try:
            print(json.dumps(dict(event=event, **fields)), flush=True)
            line = sys.stdin.buffer.readline()
            if line:
                return json.loads(line)
        except (OSError, ValueError):
            pass
        self.loop.quit()
        return {}

    def run(self):
        config = self.exchange("ready")
        if not config:
            return
        self.origin = config["origin"]
        self.form_action_policy = config["formActionPolicy"]
        GLib.io_add_watch(sys.stdin.fileno(), GLib.PRIORITY_DEFAULT, GLib.IO_HUP,
                          self.parent_disconnected)
        self.window.set_title(config["title"])
        self.window.show_all()
        self.view.load_uri(config["url"])
        try:
            self.loop.run()
        finally:
            self.cancellable.cancel()
            self.window.destroy()

    def parent_disconnected(self, *_):
        self.loop.quit()
        return GLib.SOURCE_REMOVE

    def stop(self, event):
        self.exchange(event)
        self.loop.quit()
        return True

    def decide_policy(self, view, decision, decision_type):
        if decision_type == WebKit2.PolicyDecisionType.NEW_WINDOW_ACTION:
            decision.ignore()
            return True
        if decision_type != WebKit2.PolicyDecisionType.NAVIGATION_ACTION:
            return False
        location = decision.get_navigation_action().get_request().get_uri()
        if self.exchange("navigation", location=location).get("allow"):
            decision.use()
        else:
            decision.ignore()
        return True

    def load_changed(self, view, event):
        location = view.get_uri()
        if event == WebKit2.LoadEvent.STARTED:
            self.generation += 1
            self.finished_page = None
        elif event == WebKit2.LoadEvent.COMMITTED:
            self.exchange("committed", location=location)
        elif event == WebKit2.LoadEvent.FINISHED:
            self.finished_page = (self.generation, location)
            self.inspect_finished_page()

    def load_failed(self, view, event, location, error):
        if (error.matches(WebKit2.network_error_quark(), WebKit2.NetworkError.CANCELLED)
                or error.matches(WebKit2.policy_error_quark(),
                                 WebKit2.PolicyError.FRAME_LOAD_INTERRUPTED_BY_POLICY_CHANGE)):
            return True
        return self.stop("loadError")

    def tls_failed(self, view, location, certificate, errors):
        return self.stop("tlsError")

    def authenticate(self, view, request):
        request.cancel()
        return True

    def inspect_finished_page(self):
        if self.evaluating or self.finished_page is None:
            return
        generation, location = self.finished_page
        self.finished_page = None
        if self.exchange("loaded", location=location).get("inspect"):
            self.evaluate(generation, location, {})

    def evaluate(self, generation, location, credentials):
        self.evaluating = True
        submitting = bool(credentials)
        arguments = {"authOrigin": self.origin, "expectedLocation": location,
                     "formActionPolicy": self.form_action_policy, **credentials}
        try:
            if any("\0" in value for value in arguments.values()):
                raise ValueError("NUL is not a GVariant string character")
            values = GLib.Variant("a{sv}", {key: GLib.Variant("s", value)
                                            for key, value in arguments.items()})
            self.view.call_async_javascript_function(
                PASSWORD_FORM, -1, values, "davmail-adfs", "about:davmail-adfs-password-form",
                self.cancellable, self.evaluation_finished, (generation, location, submitting))
        except (GLib.Error, TypeError, ValueError):
            self.form_result(generation, location, submitting, "error")

    def evaluation_finished(self, view, result, request):
        try:
            value = view.call_async_javascript_function_finish(result)
            status = value.to_string() if value.is_string() else "error"
        except GLib.Error:
            status = "error"
        self.form_result(*request, status)

    def form_result(self, generation, location, submitting, status):
        if submitting:
            self.exchange("submitted", status=status)
        elif generation == self.generation and self.view.get_uri() == location:
            reply = self.exchange("passwordForm", location=location, status=status)
            if "userid" in reply and "password" in reply:
                self.evaluate(generation, location, {"useridValue": reply["userid"],
                                                     "passwordValue": reply["password"]})
                return
        self.evaluating = False
        self.inspect_finished_page()


if hasattr(WebKit2.WebView, "call_async_javascript_function") and Gtk.init_check([])[0]:
    Browser().run()

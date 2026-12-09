/*
 * DavMail POP/IMAP/SMTP/CalDav/LDAP Exchange Gateway
 * Copyright (C) 2010  Mickael Guessant
 *
 * This program is free software; you can redistribute it and/or
 * modify it under the terms of the GNU General Public License
 * as published by the Free Software Foundation; either version 2
 * of the License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA  02110-1301, USA.
 */

package davmail.exchange.auth;

import davmail.exception.DavMailAuthenticationException;
import org.apache.http.client.utils.URIBuilder;
import org.codehaus.jettison.json.JSONObject;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/** One password-backed AD FS authorization in an embedded browser. */
final class AdfsOAuthBrowser {
    static final String PASSWORD_BRIDGE = "davmailAdfsCredentials";
    private static final int TIMEOUT_MINUTES = 5;
    // Evaluate in the top document and resolve the action using the browser's form semantics.
    // Use the native form submission so the browser keeps its cookies and the server's hidden fields.
    private static final String PASSWORD_FORM = String.join("\n",
            "(function (origin, formActionPolicy, capability) {",
            "  if (window !== window.top || window.location.origin !== origin) return 'absent';",
            "  var forms = document.forms;",
            "  for (var i = 0; i < forms.length; i++) {",
            "    var form = forms[i];",
            "    if (form.method !== 'post') continue;",
            "    var user = form.elements.namedItem('UserName');",
            "    var password = form.elements.namedItem('Password');",
            "    if (!(user instanceof HTMLInputElement) || !(password instanceof HTMLInputElement)",
            "        || user.name !== 'UserName' || password.name !== 'Password'",
            "        || (user.type !== 'text' && user.type !== 'email') || password.type !== 'password'",
            "        || user.matches(':disabled') || password.matches(':disabled')) continue;",
            "    var action = new URL(form.action);",
            "    if (action.origin !== origin || action.username || action.password) return 'unsafe';",
            "    if (!capability) return 'ready';",
            "    var policy = document.createElement('meta');",
            "    policy.httpEquiv = 'Content-Security-Policy';",
            "    policy.content = formActionPolicy;",
            "    document.head.appendChild(policy);",
            "    if (!form.elements.namedItem('AuthMethod')) {",
            "      var authMethod = document.createElement('input');",
            "      authMethod.type = 'hidden';",
            "      authMethod.name = 'AuthMethod';",
            "      authMethod.value = 'FormsAuthentication';",
            "      form.appendChild(authMethod);",
            "    }",
            "    form.setAttribute('action', action.href);",
            "    form.setAttribute('target', '_self');",
            "    if (typeof window." + PASSWORD_BRIDGE + " !== 'function') return 'unavailable';",
            "    var credentials = window." + PASSWORD_BRIDGE + "(capability, window.location.origin);",
            "    if (!Array.isArray(credentials) || credentials.length !== 2) return 'unavailable';",
            "    user.value = credentials[0];",
            "    password.value = credentials[1];",
            "    HTMLFormElement.prototype.submit.call(form);",
            "    return 'submitted';",
            "  }",
            "  return 'absent';",
            "})");

    private final URI authorizeUri;
    private final URI callback;
    private final String callbackPath;
    private final String origin;
    private final String formActionPolicy;
    private final String state = UUID.randomUUID().toString();
    private final CompletableFuture<String> result = new CompletableFuture<>();
    private final String userid;
    private final String password;

    // Browser navigation and evaluation callbacks run on the browser UI thread.
    private boolean checkingPage;
    private boolean submittingPassword;
    private boolean passwordSubmitted;
    private boolean passwordNavigationPending;
    private String passwordCapability;
    private URI callbackDuringSubmit;

    AdfsOAuthBrowser(URI authorizeUri, URI callback, String userid, String password) throws IOException {
        AdfsOAuthAuthenticator.checkLoginOrigin(authorizeUri);
        this.callback = callback;
        this.callbackPath = browserPath(URI.create(callback.toASCIIString()));
        try {
            this.authorizeUri = new URIBuilder(authorizeUri)
                    .setParameter("prompt", "login")
                    .setParameter("state", state)
                    .build();
        } catch (URISyntaxException e) {
            throw AdfsOAuthAuthenticator.failure("Invalid AD FS authorization URI.");
        }
        this.origin = httpsOrigin(authorizeUri);
        String callbackSource = "";
        if (!AdfsOAuthAuthenticator.isTrustedOrigin(authorizeUri, callback)) {
            // CSP limits redirect origins. The navigation listener enforces the callback path and state.
            String path = callbackPath.replace(";", "%3B").replace(",", "%2C");
            callbackSource = " " + httpsOrigin(callback) + path;
        }
        this.formActionPolicy = "form-action " + origin + callbackSource;
        this.userid = userid;
        this.password = password;
    }

    URI getAuthorizeUri() {
        return authorizeUri;
    }

    boolean isFinished() {
        return result.isDone();
    }

    String awaitCode() throws IOException {
        try {
            return result.get(TIMEOUT_MINUTES, TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw fail("AD FS sign-in was interrupted.");
        } catch (TimeoutException e) {
            throw fail("Timed out waiting for AD FS sign-in.");
        } catch (ExecutionException e) {
            throw (DavMailAuthenticationException) e.getCause();
        }
    }

    void browserUnavailable() {
        result.complete(null);
    }

    DavMailAuthenticationException fail(String message) {
        DavMailAuthenticationException exception = AdfsOAuthAuthenticator.failure(message);
        result.completeExceptionally(exception);
        return exception;
    }

    boolean allowNavigation(String location) {
        if (isFinished()) {
            return false;
        }
        URI target = parseLocation(location);
        if (target == null || !target.isAbsolute()) {
            fail("AD FS returned an invalid browser navigation URL.");
            return false;
        }
        if (AdfsOAuthAuthenticator.isTrustedOrigin(callback, target) && callbackPath.equals(browserPath(target))) {
            if (submittingPassword) {
                callbackDuringSubmit = target;
            } else {
                finishCallback(target);
            }
            return false;
        }
        if (AdfsOAuthAuthenticator.hasOAuthResponse(target, state)) {
            fail("AD FS returned a callback that does not match davmail.oauth.redirectUri.");
            return false;
        }
        // A 307 or 308 redirect can replay the password POST until the next document is committed.
        if (passwordNavigationPending && !AdfsOAuthAuthenticator.isTrustedOrigin(authorizeUri, target)) {
            fail("AD FS redirected the password request outside the configured HTTPS login origin.");
            return false;
        }
        return true;
    }

    void documentCommitted(String location) {
        if (AdfsOAuthAuthenticator.isTrustedOrigin(authorizeUri, parseLocation(location))) {
            passwordNavigationPending = false;
        }
    }

    boolean isPasswordSubmitted() {
        return passwordSubmitted;
    }

    Object[] takeCredentials(String topLocation, Object[] arguments) {
        if (passwordCapability == null || isFinished() || arguments == null || arguments.length != 2
                || !passwordCapability.equals(arguments[0]) || !origin.equals(arguments[1])
                || !AdfsOAuthAuthenticator.isTrustedOrigin(authorizeUri, parseLocation(topLocation))) {
            return null;
        }
        passwordCapability = null;
        return new Object[]{userid, password};
    }

    void documentLoaded(String location, Function<String, Object> evaluate) {
        if (isFinished() || checkingPage || passwordNavigationPending
                || !AdfsOAuthAuthenticator.isTrustedOrigin(authorizeUri, parseLocation(location))) {
            return;
        }
        checkingPage = true;
        try {
            Object form = evaluate.apply(passwordFormScript(null));
            if ("unsafe".equals(form)) {
                fail("AD FS did not provide a valid password form action on the configured HTTPS login origin.");
            } else if ("ready".equals(form) && !isFinished()) {
                if (passwordSubmitted) {
                    fail("AD FS returned to the password form after sign-in. Check your mail-client password.");
                    return;
                }
                submittingPassword = true;
                passwordNavigationPending = true;
                // SWT can print the evaluated source on timeout. Pass only a one-use capability.
                passwordCapability = UUID.randomUUID().toString();
                Object submission = evaluate.apply(passwordFormScript(passwordCapability));
                if ("unavailable".equals(submission)) {
                    fail("DavMail could not deliver credentials to the AD FS password form.");
                    return;
                }
                if (!"submitted".equals(submission) || passwordCapability != null) {
                    fail("The AD FS password form changed before DavMail could submit it.");
                    return;
                }
                passwordSubmitted = true;
                if (callbackDuringSubmit != null) {
                    finishCallback(callbackDuringSubmit);
                }
            }
        } catch (RuntimeException e) {
            // Browser script exceptions can include the script or the current URL.
            fail("DavMail could not read or submit the AD FS password form.");
        } finally {
            passwordCapability = null;
            submittingPassword = false;
            callbackDuringSubmit = null;
            checkingPage = false;
        }
    }

    private void finishCallback(URI target) {
        if (!passwordSubmitted) {
            fail("AD FS returned an OAuth callback before DavMail submitted the mail-client password.");
            return;
        }
        try {
            result.complete(AdfsOAuthAuthenticator.readCode(callback, target, state));
        } catch (DavMailAuthenticationException e) {
            result.completeExceptionally(e);
        }
    }

    private String passwordFormScript(String capability) {
        return "return " + PASSWORD_FORM + "(" + jsString(origin) + ", "
                + jsString(formActionPolicy) + ", " + (capability == null ? "null" : jsString(capability)) + ");";
    }

    private static String jsString(String value) {
        return JSONObject.quote(value, false);
    }

    private static String httpsOrigin(URI uri) {
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        return "https://" + host + (port == -1 || port == 443 ? "" : ":" + port);
    }

    private static String browserPath(URI uri) {
        String path = uri.getRawPath();
        return path.isEmpty() ? "/" : path;
    }

    private static URI parseLocation(String location) {
        if (location != null) {
            try {
                return URI.create(location);
            } catch (IllegalArgumentException ignored) {
                // A malformed browser URI cannot match the trusted origin or callback.
            }
        }
        return null;
    }
}

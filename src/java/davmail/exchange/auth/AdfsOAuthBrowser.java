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

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** One password-backed AD FS authorization in an embedded browser. */
final class AdfsOAuthBrowser {
    private static final int TIMEOUT_MINUTES = 5;

    private final URI authorizeUri;
    private final URI callback;
    private final String callbackPath;
    private final String origin;
    private final String formActionPolicy;
    private final String state = UUID.randomUUID().toString();
    private final CompletableFuture<String> result = new CompletableFuture<>();
    private final String userid;
    private final String password;

    // Browser events are serialized by the helper process connection.
    private boolean submittingPassword;
    private boolean passwordSubmitted;
    private boolean passwordNavigationPending;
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

    String getOrigin() {
        return origin;
    }

    String getFormActionPolicy() {
        return formActionPolicy;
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

    boolean canInspectPage(String location) {
        return !isFinished() && !submittingPassword && !passwordNavigationPending
                && AdfsOAuthAuthenticator.isTrustedOrigin(authorizeUri, parseLocation(location));
    }

    String[] inspectPasswordForm(String location, String status) {
        if (!canInspectPage(location)) {
            return null;
        }
        switch (status) {
            case "ready":
                if (passwordSubmitted) {
                    fail("AD FS returned to the password form after sign-in. Check your mail-client password.");
                    return null;
                }
                submittingPassword = true;
                passwordNavigationPending = true;
                return new String[]{userid, password};
            case "unsafe":
                fail("AD FS did not provide a valid password form action on the configured HTTPS login origin.");
                break;
            case "absent":
                break;
            default:
                fail("DavMail could not read the AD FS password form.");
                break;
        }
        return null;
    }

    void passwordSubmissionFinished(String status) {
        if (isFinished()) {
            return;
        }
        if (!submittingPassword || !"submitted".equals(status)) {
            fail("The AD FS password form changed before DavMail could submit it.");
            return;
        }
        submittingPassword = false;
        passwordSubmitted = true;
        if (callbackDuringSubmit != null) {
            finishCallback(callbackDuringSubmit);
            callbackDuringSubmit = null;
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

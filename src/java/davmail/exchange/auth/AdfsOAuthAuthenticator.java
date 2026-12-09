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

import davmail.Settings;
import davmail.exception.DavMailAuthenticationException;
import davmail.http.HttpClientAdapter;
import davmail.http.request.GetRequest;
import davmail.http.request.PostRequest;
import org.apache.http.Header;
import org.apache.http.HttpStatus;
import org.apache.http.NameValuePair;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.client.utils.URIUtils;
import org.apache.http.client.utils.URLEncodedUtils;
import org.apache.http.util.EntityUtils;
import org.htmlcleaner.HtmlCleaner;
import org.htmlcleaner.TagNode;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/** Password sign-in for OAuth directly against AD FS. */
final class AdfsOAuthAuthenticator {
    private static final int SC_PERMANENT_REDIRECT = 308;

    private AdfsOAuthAuthenticator() {
    }

    static boolean isAdfsTenant(String tenantId) {
        return "adfs".equalsIgnoreCase(tenantId);
    }

    static String getScope(String resource, boolean graph) {
        String scopes = graph ? Settings.getOauthScope()
                : Settings.getProperty("davmail.oauth.scope", "openid profile offline_access EWS.AccessAsUser.All");
        String prefix = resource.endsWith("/") ? resource : resource + "/";
        // An explicit resource parameter permits bare scope names. Accept already qualified scopes for it.
        return Arrays.stream(scopes.trim().split("\\s+"))
                .map(scope -> {
                    if (scope.startsWith(prefix)) {
                        return scope.substring(prefix.length()).replaceFirst("^/+", "");
                    }
                    return scope;
                })
                .collect(Collectors.joining(" "));
    }

    static void checkLoginOrigin(URI authorizeUri) throws DavMailAuthenticationException {
        if (!isTrustedOrigin(authorizeUri, authorizeUri)) {
            throw failure("Set davmail.loginUrl to the HTTPS origin of your AD FS server.");
        }
    }

    static String authenticate(HttpClientAdapter client, URI authorizeUri, String redirectUri, String userid, String password) throws IOException {
        checkLoginOrigin(authorizeUri);
        URI callback = registeredCallback(redirectUri);

        HttpRequestBase request = new GetRequest(authorizeUri);
        boolean submittedPassword = false;
        int redirects = 0;
        int maxRedirects = Settings.getIntProperty("davmail.httpMaxRedirects", 10);
        while (true) {
            try (CloseableHttpResponse response = client.execute(request)) {
                int status = response.getStatusLine().getStatusCode();
                if (HttpClientAdapter.isRedirect(status) || status == SC_PERMANENT_REDIRECT) {
                    Header header = response.getFirstHeader("Location");
                    if (header == null || header.getValue().isEmpty()) {
                        throw failure("AD FS returned an empty sign-in redirect.");
                    }
                    URI location = resolve(request.getURI(), header.getValue(), "AD FS returned an invalid sign-in redirect.");
                    if (matchesCallback(callback, location)) {
                        return readCode(callback, location, null);
                    }
                    if (!isTrustedOrigin(authorizeUri, location)) {
                        throw failure("AD FS redirected outside the configured login origin. Check davmail.loginUrl and davmail.oauth.redirectUri.");
                    }
                    for (NameValuePair parameter : queryParameters(location)) {
                        if ("code".equals(parameter.getName()) || "error".equals(parameter.getName())) {
                            throw failure("AD FS returned a callback that does not match davmail.oauth.redirectUri.");
                        }
                    }
                    if (++redirects > maxRedirects) {
                        throw failure("Too many AD FS sign-in redirects.");
                    }
                    EntityUtils.consume(response.getEntity());

                    // A 307 or 308 keeps the original method and body within the trusted origin.
                    if (status == HttpStatus.SC_TEMPORARY_REDIRECT || status == SC_PERMANENT_REDIRECT) {
                        request.setURI(location);
                    } else {
                        request = new GetRequest(location);
                    }
                } else if (!submittedPassword && status == HttpStatus.SC_OK && response.getEntity() != null) {
                    String body = EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
                    request = passwordRequest(authorizeUri, request.getURI(), body, userid, password);
                    submittedPassword = true;
                } else {
                    throw failure("AD FS sign-in did not complete (HTTP " + status
                            + "). Check your credentials, or use O365Interactive or O365Manual if additional sign-in steps such as MFA are required.");
                }
            }
        }
    }

    private static PostRequest passwordRequest(URI authorizeUri, URI pageUri, String body, String userid, String password) throws IOException {
        HtmlCleaner cleaner = new HtmlCleaner();
        cleaner.getProperties().setDeserializeEntities(true);
        TagNode document = cleaner.clean(body);
        URI baseUri = documentBase(document, pageUri);
        boolean unsafeAction = false;
        for (TagNode form : document.getElementListByName("form", true)) {
            if (!"post".equalsIgnoreCase(form.getAttributeByName("method"))) {
                continue;
            }

            boolean usernameField = false;
            boolean passwordField = false;
            List<TagNode> hiddenFields = new ArrayList<>();
            for (TagNode input : form.getElementListByName("input", true)) {
                String name = input.getAttributeByName("name");
                if (name == null || name.isEmpty() || input.hasAttribute("disabled")) {
                    continue;
                }
                String type = input.getAttributeByName("type");
                if ("UserName".equals(name)) {
                    usernameField |= type == null || "text".equalsIgnoreCase(type) || "email".equalsIgnoreCase(type);
                } else if ("Password".equals(name)) {
                    passwordField |= "password".equalsIgnoreCase(type);
                } else if ("hidden".equalsIgnoreCase(type)) {
                    hiddenFields.add(input);
                }
            }
            if (!usernameField || !passwordField) {
                continue;
            }

            String action = form.getAttributeByName("action");
            URI target;
            try {
                target = action == null || action.isEmpty() ? pageUri : resolve(baseUri, action, "Invalid AD FS password form action.");
            } catch (DavMailAuthenticationException e) {
                unsafeAction = true;
                continue;
            }
            if (!isTrustedOrigin(authorizeUri, target)) {
                unsafeAction = true;
                continue;
            }

            PostRequest request = new PostRequest(target);
            request.setRequestHeader("Referer", pageUri.toString());
            request.setParameter("UserName", userid);
            request.setParameter("Password", password);
            boolean hasAuthMethod = false;
            for (TagNode input : hiddenFields) {
                String name = input.getAttributeByName("name");
                String value = input.getAttributeByName("value");
                if ("AuthMethod".equals(name)) {
                    if (hasAuthMethod || value == null || value.isEmpty()) {
                        continue;
                    }
                    hasAuthMethod = true;
                }
                request.setParameter(name, value == null ? "" : value);
            }
            if (!hasAuthMethod) {
                request.setParameter("AuthMethod", "FormsAuthentication");
            }
            return request;
        }

        if (unsafeAction) {
            throw failure("AD FS did not provide a valid password form action on the configured HTTPS login origin.");
        }
        throw failure("AD FS did not return a password sign-in form. Use O365Interactive or O365Manual for additional sign-in steps.");
    }

    private static URI documentBase(TagNode document, URI pageUri) {
        for (TagNode base : document.getElementListByName("base", true)) {
            String href = base.getAttributeByName("href");
            if (href != null) {
                try {
                    return resolve(pageUri, href.trim(), "Invalid AD FS document base.");
                } catch (DavMailAuthenticationException e) {
                    // HTML falls back to the document URL if the first base href is invalid.
                    break;
                }
            }
        }
        return pageUri;
    }

    private static URI resolve(URI base, String value, String errorMessage) throws DavMailAuthenticationException {
        try {
            URI reference = URI.create(value);
            return base == null || reference.isAbsolute() ? reference : URIUtils.resolve(base, reference);
        } catch (IllegalArgumentException e) {
            throw failure(errorMessage);
        }
    }

    static boolean isTrustedOrigin(URI authorizeUri, URI target) {
        return target != null && "https".equalsIgnoreCase(target.getScheme()) && target.getRawUserInfo() == null
                && target.getHost() != null && target.getHost().equalsIgnoreCase(authorizeUri.getHost())
                && httpsPort(target) == httpsPort(authorizeUri);
    }

    private static int httpsPort(URI uri) {
        return uri.getPort() == -1 ? 443 : uri.getPort();
    }

    static URI registeredCallback(String redirectUri) throws DavMailAuthenticationException {
        URI callback = resolve(null, redirectUri, "Invalid davmail.oauth.redirectUri.");
        if (!callback.isAbsolute() || callback.getRawFragment() != null || callback.getRawUserInfo() != null) {
            throw failure("Set davmail.oauth.redirectUri to the registered AD FS OAuth callback URI.");
        }
        return callback;
    }

    private static boolean matchesCallback(URI callback, URI location) {
        if (location == null || !callback.getScheme().equalsIgnoreCase(location.getScheme())) {
            return false;
        }
        String host = callback.getHost();
        if (host != null) {
            return host.equalsIgnoreCase(location.getHost()) && callback.getPort() == location.getPort()
                    && location.getRawUserInfo() == null && callback.getRawPath().equals(location.getRawPath());
        }
        return callbackAddress(callback).equals(callbackAddress(location));
    }

    private static String callbackAddress(URI uri) {
        String address = uri.getRawSchemeSpecificPart();
        int queryStart = address.indexOf('?');
        return queryStart < 0 ? address : address.substring(0, queryStart);
    }

    private static List<NameValuePair> queryParameters(URI uri) {
        // An opaque callback such as urn:ietf:wg:oauth:2.0:oob has no Java URI query component.
        String address = uri.getRawSchemeSpecificPart();
        int queryStart = address.indexOf('?');
        return queryStart < 0 ? new ArrayList<>()
                : URLEncodedUtils.parse(address.substring(queryStart + 1), StandardCharsets.UTF_8, '&');
    }

    static boolean hasOAuthResponse(URI location, String state) {
        if (location == null) {
            return false;
        }
        boolean response = false;
        boolean stateMatched = false;
        for (NameValuePair parameter : queryParameters(location)) {
            String name = parameter.getName();
            response |= "code".equals(name) || "error".equals(name);
            stateMatched |= "state".equals(name) && state.equals(parameter.getValue());
        }
        return response && stateMatched;
    }

    static String readCode(URI callback, URI location, String expectedState) throws DavMailAuthenticationException {
        List<NameValuePair> parameters = queryParameters(location);
        for (NameValuePair parameter : queryParameters(callback)) {
            if (!parameters.remove(parameter)) {
                throw failure("AD FS returned a callback that does not match davmail.oauth.redirectUri.");
            }
        }
        if (location.getRawFragment() != null) {
            throw failure("AD FS returned an unexpected fragment in the OAuth callback.");
        }

        String code = null;
        boolean stateMatched = false;
        for (NameValuePair parameter : parameters) {
            if (expectedState != null && "state".equals(parameter.getName())) {
                if (stateMatched || !expectedState.equals(parameter.getValue())) {
                    throw failure("AD FS returned an invalid OAuth state.");
                }
                stateMatched = true;
            }
            if ("error".equals(parameter.getName())) {
                throw failure("AD FS refused authorization. Check your credentials, or use O365Interactive or O365Manual if additional sign-in steps are required.");
            }
            if ("code".equals(parameter.getName())) {
                if (code != null || parameter.getValue() == null || parameter.getValue().isEmpty()) {
                    throw failure("AD FS returned an invalid authorization code in the OAuth callback.");
                }
                code = parameter.getValue();
            }
        }
        if (expectedState != null && !stateMatched) {
            throw failure("AD FS returned an invalid OAuth state.");
        }
        if (code == null) {
            throw failure("AD FS did not return an authorization code in the OAuth callback.");
        }
        return code;
    }

    static DavMailAuthenticationException failure(String message) {
        return new DavMailAuthenticationException("LOG_MESSAGE", message);
    }
}

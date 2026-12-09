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

import com.sun.net.httpserver.HttpServer;
import davmail.Settings;
import davmail.exception.DavMailAuthenticationException;
import davmail.http.HttpClientAdapter;
import davmail.http.request.RestRequest;
import junit.framework.TestCase;
import org.apache.http.HttpVersion;
import org.apache.http.NameValuePair;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpEntityEnclosingRequestBase;
import org.apache.http.client.methods.HttpRequestBase;
import org.apache.http.client.utils.URIBuilder;
import org.apache.http.client.utils.URLEncodedUtils;
import org.apache.http.entity.ContentType;
import org.apache.http.entity.StringEntity;
import org.apache.http.message.BasicHttpResponse;
import org.apache.http.message.BasicNameValuePair;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public class TestAdfsOAuthAuthenticator extends TestCase {
    private static final String LOGIN = "https://adfs.example.test";
    private static final URI AUTHORIZE = URI.create(LOGIN + "/adfs/oauth2/authorize?client_id=test-client");
    private static final String CALLBACK = "https://app.example.test/oauth/callback";
    private static final String USERID = "domain\\test-user";
    private static final String MAILBOX = "user@example.test";
    private static final String PASSWORD = "test+password&only";
    private final Map<String, String> previousSettings = new HashMap<>();

    @Override
    protected void tearDown() {
        previousSettings.forEach(Settings::setProperty);
    }

    private void setSetting(String key, String value) {
        if (!previousSettings.containsKey(key)) {
            previousSettings.put(key, Settings.getProperty(key));
        }
        Settings.setProperty(key, value);
    }

    private static String passwordForm(String action) {
        return "<form action='" + action + "' method='POST'>"
                + "<input name='UserName' type='email'>"
                + "<input type='password' name='Password'>"
                + "<input type='checkbox' name='Kmsi' value='true'>"
                + "<input type='hidden' name='AuthMethod' value='FormsAuthentication'>"
                + "<input type='hidden' name='Flow' value='value&amp;state'>"
                + "</form>";
    }

    public void testOAuthEndpointsWithAndWithoutOidc() throws IOException {
        setSetting("davmail.enableOidc", "true");
        assertEndpoints("AdFs", "/AdFs/oauth2/", "scope");
        assertEndpoints("common", "/common/oauth2/v2.0/", "scope");

        setSetting("davmail.enableOidc", "false");
        assertEndpoints("adfs", "/adfs/oauth2/", "resource");
        assertEndpoints("common", "/common/oauth2/", "resource");
    }

    private static void assertEndpoints(String tenantId, String path, String expectedParameter) throws IOException {
        URI authorize = URI.create(O365Authenticator.buildAuthorizeUrl(tenantId, "test-client", CALLBACK, USERID));
        assertEquals(path + "authorize", authorize.getPath());
        assertTrue(URLEncodedUtils.parse(authorize, StandardCharsets.UTF_8).stream()
                .anyMatch(parameter -> expectedParameter.equals(parameter.getName())));

        O365Token token = new O365Token(tenantId, "test-client", CALLBACK, PASSWORD);
        assertEquals(path + "token", URI.create(token.buildTokenUrl(tenantId)).getPath());
    }

    public void testAdfsOidcAuthorizeTargetsResourceAndAcceptsQualifiedScopes() throws IOException {
        String resource = "https://mail.example.test/";
        setSetting("davmail.mode", Settings.O365_TRANSPARENT);
        setSetting("davmail.enableGraph", "false");
        setSetting("davmail.enableOidc", "true");
        setSetting("davmail.outlookUrl", resource);
        setSetting("davmail.oauth.scope", null);

        List<NameValuePair> adfs = authorizeParameters("adfs");
        assertTrue(adfs.contains(new BasicNameValuePair("resource", resource)));
        assertTrue(adfs.contains(new BasicNameValuePair("scope", "openid profile offline_access EWS.AccessAsUser.All")));

        String qualifiedScopes = "openid " + resource + "/EWS.AccessAsUser.All " + resource + "some_scope email";
        setSetting("davmail.oauth.scope", qualifiedScopes);
        adfs = authorizeParameters("adfs");
        assertTrue(adfs.contains(new BasicNameValuePair("resource", resource)));
        assertTrue(adfs.contains(new BasicNameValuePair("scope", "openid EWS.AccessAsUser.All some_scope email")));

        List<NameValuePair> entra = authorizeParameters("common");
        assertFalse(entra.stream().anyMatch(parameter -> "resource".equals(parameter.getName())));
        assertTrue(entra.contains(new BasicNameValuePair("scope", qualifiedScopes)));
    }

    public void testAdfsOidcRefreshTargetsResource() throws IOException {
        String resource = "https://mail.example.test/";
        setSetting("davmail.mode", Settings.O365_TRANSPARENT);
        setSetting("davmail.enableGraph", "false");
        setSetting("davmail.enableOidc", "true");
        setSetting("davmail.outlookUrl", resource);

        O365Token adfs = new O365Token("adfs", "test-client", CALLBACK, PASSWORD);
        adfs.setRefreshToken("adfs-refresh-token");
        RestRequest adfsRequest = adfs.buildRefreshRequest();
        assertEquals("/adfs/oauth2/token", adfsRequest.getURI().getPath());
        List<NameValuePair> parameters = URLEncodedUtils.parse(adfsRequest.getEntity());
        assertTrue(parameters.contains(new BasicNameValuePair("resource", resource)));
        assertTrue(parameters.contains(new BasicNameValuePair("refresh_token", "adfs-refresh-token")));

        O365Token entra = new O365Token("common", "test-client", CALLBACK, PASSWORD);
        assertFalse(URLEncodedUtils.parse(entra.buildRefreshRequest().getEntity()).stream()
                .anyMatch(parameter -> "resource".equals(parameter.getName())));
    }

    public void testAdfsTokenReadsUpnFromAccessToken() throws Exception {
        O365Token token = new O365Token("adfs", "test-client", CALLBACK, PASSWORD);
        String accessToken = jwt(new JSONObject().put("upn", "user@example.test"));
        token.setJsonToken(tokenResponse(accessToken).put("refresh_token", "test-refresh-token"));
        assertEquals("user@example.test", token.getUsername());
        assertEquals(accessToken, token.getAccessToken());
    }

    public void testAdfsTokenPreservesUniqueNameWhenUpnIsAvailable() throws Exception {
        O365Token token = new O365Token("adfs", "test-client", CALLBACK, PASSWORD);
        String accessToken = jwt(new JSONObject().put("upn", "user@example.test"));
        String idToken = jwt(new JSONObject().put("unique_name", USERID));
        token.setJsonToken(tokenResponse(accessToken).put("id_token", idToken).put("refresh_token", "test-refresh-token"));
        assertEquals(USERID, token.getUsername());
    }

    public void testAdfsTokenPreservesPreferredUsernameWhenUpnIsAvailable() throws Exception {
        O365Token token = new O365Token("adfs", "test-client", CALLBACK, PASSWORD);
        String idToken = jwt(new JSONObject().put("preferred_username", USERID).put("upn", "user@example.test"));
        token.setJsonToken(tokenResponse("access-token").put("id_token", idToken).put("refresh_token", "test-refresh-token"));
        assertEquals(USERID, token.getUsername());
    }

    public void testAdfsRefreshKeepsRefreshTokenUntilItRotates() throws Exception {
        O365Token token = new O365Token("adfs", "test-client", CALLBACK, PASSWORD);
        token.setRefreshToken("old-refresh-token");
        String accessToken = jwt(new JSONObject().put("unique_name", "user@example.test"));
        token.setJsonToken(tokenResponse(accessToken));
        assertEquals("old-refresh-token", token.getRefreshToken());
        assertEquals(accessToken, token.getAccessToken());

        token.setJsonToken(tokenResponse("renewed-access-token").put("refresh_token", "new-refresh-token"));
        assertEquals("new-refresh-token", token.getRefreshToken());
        assertEquals("user@example.test", token.getUsername());
        assertEquals("renewed-access-token", token.getAccessToken());
    }

    public void testAdfsEwsUsesAccessTokenScopeWhenResponseListsOidcScopes() throws Exception {
        setSetting("davmail.mode", Settings.O365_TRANSPARENT);
        setSetting("davmail.enableGraph", "false");
        O365Token token = new O365Token("adfs", "test-client", CALLBACK, PASSWORD);
        String accessToken = jwt(new JSONObject().put("upn", MAILBOX)
                .put("scp", "user_impersonation EWS.AccessAsUser.All offline_access"));
        token.setJsonToken(tokenResponse(accessToken).put("refresh_token", "original-refresh-token")
                .put("scope", "openid profile offline_access"));
        assertEquals(accessToken, token.getAccessToken());

        String otherUserToken = jwt(new JSONObject().put("upn", "other@example.test")
                .put("scp", "EWS.AccessAsUser.All.Extra"));
        assertAdfsEwsScopeRejected(token, tokenResponse(otherUserToken).put("refresh_token", "unexpected-refresh-token")
                .put("scope", "openid profile offline_access"));
        assertAdfsEwsScopeRejected(token, tokenResponse(accessToken).put("refresh_token", "unexpected-refresh-token")
                .put("scope", "openid Mail.ReadWrite"));

        assertEquals(MAILBOX, token.getUsername());
        assertEquals(accessToken, token.getAccessToken());
        assertEquals("original-refresh-token", token.getRefreshToken());
    }

    public void testAdfsEwsReadsArrayValuedAccessTokenScopes() throws Exception {
        setSetting("davmail.mode", Settings.O365_TRANSPARENT);
        setSetting("davmail.enableGraph", "false");
        setSetting("davmail.outlookUrl", "https://mail.example.test/");
        O365Token token = new O365Token("adfs", "test-client", CALLBACK, PASSWORD);
        JSONArray scopes = new JSONArray().put("user_impersonation")
                .put("EAS.AccessAsUser.All").put("EWS.AccessAsUser.All").put("offline_access");
        String accessToken = jwt(new JSONObject().put("upn", MAILBOX).put("scp", scopes));
        token.setJsonToken(tokenResponse(accessToken).put("refresh_token", "original-refresh-token")
                .put("scope", "openid profile offline_access"));
        assertEquals(accessToken, token.getAccessToken());

        String qualifiedToken = jwt(new JSONObject().put("upn", MAILBOX)
                .put("scp", new JSONArray().put("https://mail.example.test//EWS.AccessAsUser.All")));
        token.setJsonToken(tokenResponse(qualifiedToken).put("scope", "openid profile offline_access"));
        assertEquals(qualifiedToken, token.getAccessToken());

        String incompatibleToken = jwt(new JSONObject().put("upn", MAILBOX)
                .put("scp", new JSONArray().put("EWS.AccessAsUser.All.Extra")
                        .put("https://other.example.test/EWS.AccessAsUser.All")));
        assertAdfsEwsScopeRejected(token, tokenResponse(incompatibleToken).put("scope", "openid profile offline_access"));
    }

    private static void assertAdfsEwsScopeRejected(O365Token token, JSONObject response) throws IOException {
        try {
            token.setJsonToken(response);
            fail("Expected an incompatible AD FS token to be rejected");
        } catch (DavMailAuthenticationException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("EWS.AccessAsUser.All"));
        }
    }

    public void testAdfsInvalidGrantKeepsDefaultEwsScope() throws Exception {
        setSetting("davmail.mode", Settings.O365_TRANSPARENT);
        setSetting("davmail.enableGraph", "false");
        setSetting("davmail.enableOidc", "true");
        setSetting("davmail.oauth.scope", null);

        JSONObject invalidGrant = new JSONObject().put("error", "invalid_grant");
        assertInvalidGrant(new O365Token("adfs", "test-client", CALLBACK, PASSWORD), invalidGrant);
        assertNull(Settings.getProperty("davmail.oauth.scope"));
        assertTrue(authorizeParameters("adfs").contains(new BasicNameValuePair(
                "scope", "openid profile offline_access EWS.AccessAsUser.All")));

        assertInvalidGrant(new O365Token("common", "test-client", CALLBACK, PASSWORD), invalidGrant);
        assertEquals("openid profile offline_access Mail.ReadWrite", Settings.getProperty("davmail.oauth.scope"));
    }

    private static void assertInvalidGrant(O365Token token, JSONObject invalidGrant) throws IOException {
        try {
            token.setJsonToken(invalidGrant);
            fail("Expected invalid grant to fail");
        } catch (DavMailAuthenticationException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("invalid_grant"));
        }
    }

    public void testDirectAdfsVerifiesMailboxBeforeAcceptingTokens() throws Exception {
        setSetting("davmail.mode", Settings.O365_TRANSPARENT);
        setSetting("davmail.enableGraph", "false");
        String matchingIdToken = jwt(new JSONObject().put("unique_name", USERID).put("upn", "USER@example.test"));
        String otherIdToken = jwt(new JSONObject().put("unique_name", USERID).put("upn", "other@example.test"));
        String matchingAccessToken = jwt(new JSONObject().put("upn", MAILBOX));
        String unrelatedAccessToken = jwt(new JSONObject().put("sub", MAILBOX));
        AtomicReference<JSONObject> response = new AtomicReference<>();
        Path tokenFile = Files.createTempFile("davmail-adfs-test-", ".properties");
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            setSetting("davmail.oauth.tokenFilePath", tokenFile.toString());
            setSetting("davmail.oauth.persistToken", "true");
            setSetting("davmail.loginUrl", "http://127.0.0.1:" + server.getAddress().getPort());
            setSetting("davmail.enableProxy", "false");
            server.createContext("/adfs/oauth2/token", exchange -> {
                try (InputStream input = exchange.getRequestBody()) {
                    byte[] buffer = new byte[256];
                    while (input.read(buffer) != -1) {
                        // Drain the request before responding.
                    }
                }
                byte[] body = response.get().toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream output = exchange.getResponseBody()) {
                    output.write(body);
                }
            });
            server.start();

            response.set(tokenResponse(unrelatedAccessToken).put("id_token", otherIdToken)
                    .put("refresh_token", "unexpected-refresh-token"));
            try {
                O365Token.build("adfs", "test-client", CALLBACK, "code", PASSWORD, MAILBOX);
                fail("Expected a fresh token for another mailbox to be rejected");
            } catch (DavMailAuthenticationException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("username claim matching"));
            }
            assertNull(Settings.loadRefreshToken(MAILBOX));
            assertNull(Settings.loadRefreshToken("other@example.test"));
            assertNull(Settings.loadRefreshToken(USERID));

            response.set(tokenResponse("access-token").put("id_token", matchingIdToken)
                    .put("refresh_token", "original-refresh-token"));
            O365Token token = O365Token.build("adfs", "test-client", CALLBACK, "code", PASSWORD, MAILBOX);
            assertEquals(MAILBOX, token.getUsername());
            String savedRefreshToken = Settings.loadRefreshToken(MAILBOX);
            assertNotNull(savedRefreshToken);
            assertNull(Settings.loadRefreshToken(USERID));

            response.set(tokenResponse("refreshed-access-token"));
            token.refreshToken();
            assertEquals(MAILBOX, token.getUsername());
            assertEquals("refreshed-access-token", token.getAccessToken());
            assertEquals("original-refresh-token", token.getRefreshToken());
            savedRefreshToken = Settings.loadRefreshToken(MAILBOX);

            String otherAccessToken = jwt(new JSONObject().put("upn", "other@example.test"));
            response.set(tokenResponse(otherAccessToken).put("refresh_token", "unexpected-refresh-token")
                    .put("expires_in", 1));
            try {
                token.refreshToken();
                fail("Expected a refresh for another mailbox to be rejected");
            } catch (DavMailAuthenticationException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("username claim matching"));
            }
            assertEquals(MAILBOX, token.getUsername());
            assertEquals("refreshed-access-token", token.getAccessToken());
            assertEquals("original-refresh-token", token.getRefreshToken());
            assertEquals(savedRefreshToken, Settings.loadRefreshToken(MAILBOX));

            response.set(tokenResponse(matchingAccessToken).put("id_token", jwt(new JSONObject().put("unique_name", USERID))));
            O365Token loaded = O365Token.load("adfs", "test-client", CALLBACK, MAILBOX, PASSWORD, true);
            assertNotNull(loaded);
            assertEquals(MAILBOX, loaded.getUsername());
            assertEquals("original-refresh-token", loaded.getRefreshToken());
            savedRefreshToken = Settings.loadRefreshToken(MAILBOX);

            response.set(tokenResponse(unrelatedAccessToken).put("refresh_token", "unexpected-refresh-token"));
            assertNull(O365Token.load("adfs", "test-client", CALLBACK, MAILBOX, PASSWORD, true));
            assertEquals(savedRefreshToken, Settings.loadRefreshToken(MAILBOX));

            response.set(tokenResponse(matchingAccessToken).put("refresh_token", "unexpected-refresh-token")
                    .put("scope", "openid profile offline_access"));
            assertNull(O365Token.load("adfs", "test-client", CALLBACK, MAILBOX, PASSWORD, true));
            assertEquals(savedRefreshToken, Settings.loadRefreshToken(MAILBOX));
        } finally {
            server.stop(0);
            Files.deleteIfExists(tokenFile);
        }
    }

    public void testEntraKeepsUniqueNameAndRequiresReplacementRefreshToken() throws Exception {
        O365Token token = new O365Token("common", "test-client", CALLBACK, PASSWORD);
        String accessToken = jwt(new JSONObject().put("upn", "user@example.test").put("unique_name", USERID));
        token.setJsonToken(tokenResponse(accessToken).put("refresh_token", "entra-refresh-token"));
        assertEquals(USERID, token.getUsername());

        try {
            token.setJsonToken(tokenResponse(accessToken));
            fail("Expected Entra token refresh to require a refresh token");
        } catch (IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("refresh_token"));
        }
    }

    private static List<NameValuePair> authorizeParameters(String tenant) throws IOException {
        URI authorize = URI.create(O365Authenticator.buildAuthorizeUrl(tenant, "test-client", CALLBACK, USERID));
        return URLEncodedUtils.parse(authorize, StandardCharsets.UTF_8);
    }

    private static JSONObject tokenResponse(String accessToken) throws Exception {
        return new JSONObject().put("access_token", accessToken).put("expires_in", 3600);
    }

    private static String jwt(JSONObject claims) {
        return "header." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(claims.toString().getBytes(StandardCharsets.UTF_8)) + ".signature";
    }

    public void testDirectAuthorizeFormAndRedirects() throws IOException {
        String body = "<a href='" + LOGIN + "'>Sign in to AD FS</a>"
                + "<form method='post' action='https://other.example.test/home-realm'>"
                + "<input type='hidden' name='UserName'><input type='hidden' name='AuthMethod'></form>"
                + passwordForm("/adfs/oauth2/authorize?client_id=test-client&amp;flow=abc");

        try (ScriptedClient client = new ScriptedClient(
                get(AUTHORIZE.toString(), 302, "/adfs/login"),
                get(LOGIN + "/adfs/login", 200, body),
                post(LOGIN + "/adfs/oauth2/authorize?client_id=test-client&flow=abc", 303, "resume?flow=abc"),
                get(LOGIN + "/adfs/oauth2/resume?flow=abc", 302, "?flow=complete"),
                get(LOGIN + "/adfs/oauth2/resume?flow=complete", 302, CALLBACK + "?state=returned&code=test%2B%26%3Dcode"))) {
            assertEquals("test+&=code", authenticate(client, CALLBACK));
            assertTrue(client.steps.isEmpty());
        }
    }

    public void testRelativeActionUsesFirstDocumentBaseWithHref() throws IOException {
        String body = "<head><base target='_self'><base href='../forms/'><base href='/unused/'></head>"
                + passwordForm("submit");
        try (ScriptedClient client = new ScriptedClient(
                get(AUTHORIZE.toString(), 200, body),
                post(LOGIN + "/adfs/forms/submit", 302, CALLBACK + "?code=test-code"))) {
            assertEquals("test-code", authenticate(client, CALLBACK));
        }
    }

    public void testRelativeActionCannotPostToOffOriginDocumentBase() throws IOException {
        String body = "<head><base href='https://other.example.test/'></head>" + passwordForm("submit");
        try (ScriptedClient client = new ScriptedClient(get(AUTHORIZE.toString(), 200, body))) {
            assertFailure(client, CALLBACK, "configured HTTPS login origin");
        }
    }

    public void testEmptyActionPostsToPageDespiteDocumentBase() throws IOException {
        String body = "<head><base href='https://other.example.test/'></head>" + passwordForm("");
        try (ScriptedClient client = new ScriptedClient(
                get(AUTHORIZE.toString(), 200, body),
                post(AUTHORIZE.toString(), 302, CALLBACK + "?code=test-code"))) {
            assertEquals("test-code", authenticate(client, CALLBACK));
        }
    }

    public void testCallbackWithRegisteredQuery() throws IOException {
        try (ScriptedClient client = new ScriptedClient(
                get(AUTHORIZE.toString(), 200, passwordForm("authorize")),
                post(LOGIN + "/adfs/oauth2/authorize", 302, CALLBACK + "?code=test-code&destination=app"))) {
            assertEquals("test-code", authenticate(client, CALLBACK + "?destination=app"));
            assertTrue(client.steps.isEmpty());
        }
    }

    public void testCallbackHostMatchingIsCaseInsensitive() throws IOException {
        String callback = "HTTPS://ADFS.example.test/adfs/oauth2/nativeclient";
        try (ScriptedClient client = new ScriptedClient(
                get(AUTHORIZE.toString(), 302, "/adfs/oauth2/nativeclient?code=test-code"))) {
            assertEquals("test-code", authenticate(client, callback));
            assertTrue(client.steps.isEmpty());
        }
    }

    public void testIntegratedSignInWithOpaqueCallback() throws IOException {
        String callback = "urn:ietf:wg:oauth:2.0:oob";
        try (ScriptedClient client = new ScriptedClient(
                get(AUTHORIZE.toString(), 302, callback + "?code=test-code"))) {
            assertEquals("test-code", authenticate(client, callback));
            assertTrue(client.steps.isEmpty());
        }
    }

    public void testSameOriginTemporaryRedirect() throws IOException {
        try (ScriptedClient client = new ScriptedClient(
                get(AUTHORIZE.toString(), 200, passwordForm("/adfs/login")),
                post(LOGIN + "/adfs/login", 308, "https://adfs.example.test:443/adfs/login2"),
                post("https://adfs.example.test:443/adfs/login2", 302, CALLBACK + "?code=test-code"))) {
            assertEquals("test-code", authenticate(client, CALLBACK));
            assertTrue(client.steps.isEmpty());
        }
    }

    public void testUnsafeFormActionsNeverReceivePassword() throws IOException {
        for (String action : Arrays.asList("//other.example.test/adfs/login",
                "http://adfs.example.test/adfs/login", "https://adfs.example.test:444/adfs/login",
                "https://user@adfs.example.test/adfs/login")) {
            try (ScriptedClient client = new ScriptedClient(
                    get(AUTHORIZE.toString(), 200, passwordForm(action)))) {
                assertFailure(client, CALLBACK, "configured HTTPS login origin");
            }
        }
    }

    public void testOffOriginRedirectIsNeverRequested() throws IOException {
        try (ScriptedClient client = new ScriptedClient(
                get(AUTHORIZE.toString(), 200, passwordForm("/adfs/login")),
                post(LOGIN + "/adfs/login", 307, "//other.example.test/adfs/login"))) {
            assertFailure(client, CALLBACK, "outside the configured login origin");
        }
    }

    public void testCallbackPathMustMatchExactly() throws IOException {
        String callback = LOGIN + "/adfs/oauth2/nativeclient";
        try (ScriptedClient client = new ScriptedClient(
                get(AUTHORIZE.toString(), 302, callback + "/unexpected?code=test-secret"))) {
            assertFailure(client, callback, "does not match davmail.oauth.redirectUri");
        }
    }

    public void testCallbackCannotContainDuplicateCodes() throws IOException {
        try (ScriptedClient client = new ScriptedClient(
                get(AUTHORIZE.toString(), 302, CALLBACK + "?code=test-secret&code=duplicate"))) {
            assertFailure(client, CALLBACK, "invalid authorization code");
        }
    }

    public void testCallbackErrorsOmitTheDescription() throws IOException {
        try (ScriptedClient client = new ScriptedClient(
                get(AUTHORIZE.toString(), 302, CALLBACK + "?error=interaction_required&error_description=test-secret"))) {
            assertFailure(client, CALLBACK, "O365Interactive");
        }
    }

    public void testAdditionalSignInPageRequiresInteractiveMode() throws IOException {
        try (ScriptedClient client = new ScriptedClient(
                get(AUTHORIZE.toString(), 200, passwordForm("?step=password")),
                post(LOGIN + "/adfs/oauth2/authorize?step=password", 200,
                        "<form method='post'>Enter your verification code. test-secret</form>"))) {
            assertFailure(client, CALLBACK, "MFA");
        }
    }

    public void testDesktopRequiresFreshPasswordAndOAuthState() throws IOException {
        AdfsOAuthBrowser signIn = new AdfsOAuthBrowser(AUTHORIZE, URI.create(CALLBACK), USERID, PASSWORD);
        List<NameValuePair> parameters = URLEncodedUtils.parse(signIn.getAuthorizeUri(), StandardCharsets.UTF_8);
        assertTrue(parameters.contains(new BasicNameValuePair("prompt", "login")));
        assertNotNull(browserState(signIn));
        assertFalse(signIn.allowNavigation(browserCallback(signIn)));
        assertBrowserFailure(signIn, "before DavMail submitted the mail-client password");
    }

    public void testDesktopIgnoresUntrustedDocumentsAndSubmitsOnce() throws IOException {
        AdfsOAuthBrowser signIn = new AdfsOAuthBrowser(AUTHORIZE, URI.create(CALLBACK), USERID, PASSWORD);
        for (String untrusted : Arrays.asList("https://other.example.test/adfs/login",
                "http://adfs.example.test/adfs/login", "https://adfs.example.test:444/adfs/login",
                "https://user@adfs.example.test/adfs/login")) {
            signIn.documentLoaded(untrusted, script -> {
                fail("DavMail evaluated a password script on an untrusted document");
                return null;
            });
        }

        submitBrowserPassword(signIn);
        signIn.documentLoaded(AUTHORIZE.toString(), script -> {
            fail("DavMail evaluated the previous form again while the password request was pending");
            return null;
        });
        signIn.documentCommitted(LOGIN + "/adfs/login");
        signIn.documentLoaded(LOGIN + "/adfs/login", script -> {
            assertFalse(script.contains(PASSWORD));
            return "ready";
        });
        assertBrowserFailure(signIn, "returned to the password form");
    }

    public void testDesktopDoesNotSubmitToAnUnsafeFormAction() throws IOException {
        AdfsOAuthBrowser signIn = new AdfsOAuthBrowser(AUTHORIZE, URI.create(CALLBACK), USERID, PASSWORD);
        signIn.documentLoaded(AUTHORIZE.toString(), script -> {
            assertFalse(script.contains(PASSWORD));
            return "unsafe";
        });
        assertBrowserFailure(signIn, "valid password form action");
    }

    public void testDesktopRejectsOtherOriginsDuringPasswordRedirects() throws IOException {
        AdfsOAuthBrowser signIn = new AdfsOAuthBrowser(AUTHORIZE, URI.create(CALLBACK), USERID, PASSWORD);
        submitBrowserPassword(signIn);
        assertTrue(signIn.allowNavigation(LOGIN + "/adfs/login"));
        assertFalse(signIn.allowNavigation("https://other.example.test/adfs/login"));
        assertBrowserFailure(signIn, "redirected the password request outside");
    }

    public void testDesktopCspLimitsFormActionToLoginAndCallback() throws IOException {
        String callback = "https://app.example.test:444/oauth;step,callback?destination=app";
        AdfsOAuthBrowser signIn = new AdfsOAuthBrowser(AUTHORIZE, URI.create(callback), USERID, PASSWORD);
        signIn.documentLoaded(AUTHORIZE.toString(), script -> {
            assertTrue(script.contains("form-action https://adfs.example.test https://app.example.test:444/oauth%3Bstep%2Ccallback"));
            assertFalse(script.contains("destination=app"));
            return "absent";
        });
    }

    public void testDesktopAllowsMfaNavigationAfterCommittedPasswordResponse() throws IOException {
        AdfsOAuthBrowser signIn = new AdfsOAuthBrowser(AUTHORIZE, URI.create(CALLBACK), USERID, PASSWORD);
        submitBrowserPassword(signIn);
        signIn.documentCommitted(LOGIN + "/adfs/mfa");
        assertTrue(signIn.allowNavigation("https://provider.example.test/mfa"));
        assertTrue(signIn.allowNavigation(CALLBACK + "-extra?state=" + browserState(signIn)));
        assertFalse(signIn.isFinished());
        assertFalse(signIn.allowNavigation(browserCallback(signIn)));
        assertEquals("test+code", signIn.awaitCode());
    }

    public void testDesktopInterceptsCallbackDuringPasswordSubmission() throws IOException {
        AdfsOAuthBrowser signIn = new AdfsOAuthBrowser(AUTHORIZE, URI.create(CALLBACK), USERID, PASSWORD);
        signIn.documentLoaded(AUTHORIZE.toString(), script -> {
            if (script.endsWith(", null);")) {
                return "ready";
            }
            assertNotNull(signIn.takeCredentials(AUTHORIZE.toString(), bridgeArguments(script)));
            assertFalse(signIn.allowNavigation(browserCallback(signIn)));
            assertFalse(signIn.isFinished());
            return "submitted";
        });
        assertEquals("test+code", signIn.awaitCode());
    }

    public void testDesktopMatchesCallbackWithOmittedDefaultHttpsPort() throws IOException {
        String callback = "https://app.example.test:443/oauth/callback";
        AdfsOAuthBrowser signIn = new AdfsOAuthBrowser(AUTHORIZE, URI.create(callback), USERID, PASSWORD);
        submitBrowserPassword(signIn);
        assertFalse(signIn.allowNavigation(browserCallback(signIn)));
        assertEquals("test+code", signIn.awaitCode());
    }

    public void testDesktopMatchesRootCallbackAndPreservesRegisteredUri() throws IOException, URISyntaxException {
        String callback = "https://app.example.test?destination=app";
        URI authorize = new URIBuilder(AUTHORIZE).addParameter("redirect_uri", callback).build();
        AdfsOAuthBrowser signIn = new AdfsOAuthBrowser(authorize, URI.create(callback), USERID, PASSWORD);
        List<NameValuePair> parameters = URLEncodedUtils.parse(signIn.getAuthorizeUri(), StandardCharsets.UTF_8);
        assertTrue(parameters.contains(new BasicNameValuePair("redirect_uri", callback)));
        submitBrowserPassword(signIn);
        assertFalse(signIn.allowNavigation("https://app.example.test/?destination=app&code=test%2Bcode&state=" + browserState(signIn)));
        assertEquals("test+code", signIn.awaitCode());
    }

    public void testDesktopNeverLoadsOAuthResponseAtWrongAddress() throws IOException {
        AdfsOAuthBrowser signIn = new AdfsOAuthBrowser(AUTHORIZE, URI.create(CALLBACK), USERID, PASSWORD);
        submitBrowserPassword(signIn);
        signIn.documentCommitted(LOGIN + "/adfs/mfa");
        assertFalse(signIn.allowNavigation(CALLBACK + "-extra?code=test-secret&state=" + browserState(signIn)));
        assertBrowserFailure(signIn, "does not match davmail.oauth.redirectUri");
    }

    public void testDesktopNeverLoadsMalformedCallback() throws IOException {
        AdfsOAuthBrowser signIn = new AdfsOAuthBrowser(AUTHORIZE, URI.create(CALLBACK), USERID, PASSWORD);
        submitBrowserPassword(signIn);
        signIn.documentCommitted(LOGIN + "/adfs/mfa");
        assertFalse(signIn.allowNavigation(CALLBACK + "?code=test-secret&state=" + browserState(signIn) + "&extra=%"));
        assertBrowserFailure(signIn, "invalid browser navigation URL");
    }

    public void testDesktopBrowserUnavailableWhenTlsChecksAreDisabled() throws IOException {
        String property = "org.eclipse.swt.internal.webkitgtk.ignoretlserrors";
        String previousValue = System.setProperty(property, "true");
        try {
            AdfsOAuthBrowser signIn = new AdfsOAuthBrowser(AUTHORIZE, URI.create(CALLBACK), USERID, PASSWORD);
            assertNull(AdfsOAuthBrowserSwt.authenticate(signIn));
            assertTrue(signIn.isFinished());
            assertFalse(signIn.isPasswordSubmitted());
        } finally {
            if (previousValue == null) {
                System.clearProperty(property);
            } else {
                System.setProperty(property, previousValue);
            }
        }
    }

    public void testDesktopRejectsMissingMismatchedAndDuplicatedState() throws IOException {
        for (String append : Arrays.asList("", "&state=test-secret", "&state=%1$s&state=%1$s")) {
            AdfsOAuthBrowser signIn = new AdfsOAuthBrowser(AUTHORIZE, URI.create(CALLBACK), USERID, PASSWORD);
            submitBrowserPassword(signIn);
            String state = String.format(append, browserState(signIn));
            assertFalse(signIn.allowNavigation(CALLBACK + "?code=test-secret" + state));
            assertBrowserFailure(signIn, "invalid OAuth state");
        }
    }

    public void testDesktopCancellationStopsEvaluationAndNavigation() throws IOException {
        AdfsOAuthBrowser signIn = new AdfsOAuthBrowser(AUTHORIZE, URI.create(CALLBACK), USERID, PASSWORD);
        signIn.documentLoaded(AUTHORIZE.toString(), script -> {
            assertFalse(script.contains(PASSWORD));
            signIn.fail("Window was closed");
            return "ready";
        });
        assertFalse(signIn.allowNavigation(browserCallback(signIn)));
        assertBrowserFailure(signIn, "Window was closed");
    }

    public void testDesktopCredentialBridgeRequiresActiveCapabilityAndBothOrigins() throws IOException {
        AdfsOAuthBrowser signIn = new AdfsOAuthBrowser(AUTHORIZE, URI.create(CALLBACK), USERID, PASSWORD);
        AtomicReference<Object[]> arguments = new AtomicReference<>();
        signIn.documentLoaded(AUTHORIZE.toString(), script -> {
            if (script.endsWith(", null);")) {
                assertNull(signIn.takeCredentials(AUTHORIZE.toString(), new Object[]{browserState(signIn), LOGIN}));
                return "ready";
            }
            Object[] valid = bridgeArguments(script);
            arguments.set(valid);
            assertFalse(browserState(signIn).equals(valid[0]));
            assertNull(signIn.takeCredentials(AUTHORIZE.toString(), null));
            assertNull(signIn.takeCredentials(AUTHORIZE.toString(), new Object[]{valid[0]}));
            assertNull(signIn.takeCredentials(AUTHORIZE.toString(), new Object[]{UUID.randomUUID().toString(), LOGIN}));
            assertNull(signIn.takeCredentials(AUTHORIZE.toString(), new Object[]{valid[0], "https://other.example.test"}));
            assertNull(signIn.takeCredentials("https://other.example.test/adfs/login", valid));
            assertTrue(Arrays.equals(new Object[]{USERID, PASSWORD}, signIn.takeCredentials(AUTHORIZE.toString(), valid)));
            assertNull(signIn.takeCredentials(AUTHORIZE.toString(), valid));
            return "submitted";
        });
        assertTrue(signIn.isPasswordSubmitted());
        assertNull(signIn.takeCredentials(AUTHORIZE.toString(), arguments.get()));
    }

    public void testDesktopRevokesUnusedCapabilityWhenSubmissionFailsOrIsCancelled() throws IOException {
        for (boolean cancel : new boolean[]{false, true}) {
            AdfsOAuthBrowser signIn = new AdfsOAuthBrowser(AUTHORIZE, URI.create(CALLBACK), USERID, PASSWORD);
            AtomicReference<Object[]> arguments = new AtomicReference<>();
            signIn.documentLoaded(AUTHORIZE.toString(), script -> {
                if (script.endsWith(", null);")) {
                    return "ready";
                }
                arguments.set(bridgeArguments(script));
                if (cancel) {
                    signIn.fail("Window was closed");
                    assertNull(signIn.takeCredentials(AUTHORIZE.toString(), arguments.get()));
                }
                // A reported submission is invalid until the capability has been used.
                return "submitted";
            });
            assertFalse(signIn.isPasswordSubmitted());
            assertNull(signIn.takeCredentials(AUTHORIZE.toString(), arguments.get()));
            assertBrowserFailure(signIn, cancel ? "Window was closed" : "password form changed");
        }
    }

    private static void submitBrowserPassword(AdfsOAuthBrowser signIn) {
        AtomicInteger evaluations = new AtomicInteger();
        signIn.documentLoaded(AUTHORIZE.toString(), script -> {
            if (evaluations.getAndIncrement() == 0) {
                assertFalse(script.contains(PASSWORD));
                assertTrue(script.endsWith(", null);"));
                return "ready";
            }
            assertTrue(script.contains("document.head.appendChild(policy)"));
            assertTrue(Arrays.equals(new Object[]{USERID, PASSWORD}, signIn.takeCredentials(AUTHORIZE.toString(), bridgeArguments(script))));
            return "submitted";
        });
        assertEquals(2, evaluations.get());
    }

    private static Object[] bridgeArguments(String script) {
        assertFalse(script.contains(PASSWORD));
        assertFalse(script.contains("domain\\\\test-user"));
        assertTrue(script.contains("window !== window.top || window.location.origin !== origin"));
        assertTrue(script.contains(AdfsOAuthBrowser.PASSWORD_BRIDGE + "(capability, window.location.origin)"));
        String capability = script.substring(script.lastIndexOf(", \"") + 3, script.lastIndexOf('"'));
        assertEquals(capability, UUID.fromString(capability).toString());
        return new Object[]{capability, LOGIN};
    }

    private static String browserState(AdfsOAuthBrowser signIn) {
        return URLEncodedUtils.parse(signIn.getAuthorizeUri(), StandardCharsets.UTF_8).stream()
                .filter(parameter -> "state".equals(parameter.getName()))
                .map(NameValuePair::getValue).findFirst().orElse(null);
    }

    private static String browserCallback(AdfsOAuthBrowser signIn) {
        return CALLBACK + "?code=test%2Bcode&state=" + browserState(signIn);
    }

    private static void assertBrowserFailure(AdfsOAuthBrowser signIn, String expectedMessage) throws IOException {
        assertTrue("The AD FS browser attempt is still in progress", signIn.isFinished());
        try {
            signIn.awaitCode();
            fail("Expected AD FS browser sign-in to fail");
        } catch (DavMailAuthenticationException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(expectedMessage));
            assertFalse(e.getMessage().contains("test-secret"));
            assertFalse(e.getMessage().contains(PASSWORD));
        }
    }

    private static String authenticate(ScriptedClient client, String callback) throws IOException {
        return AdfsOAuthAuthenticator.authenticate(client, AUTHORIZE, callback, USERID, PASSWORD);
    }

    private static void assertFailure(ScriptedClient client, String callback, String expectedMessage) throws IOException {
        try {
            authenticate(client, callback);
            fail("Expected AD FS sign-in to fail");
        } catch (DavMailAuthenticationException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(expectedMessage));
            assertFalse(e.getMessage().contains("test-secret"));
            assertFalse(e.getMessage().contains(PASSWORD));
        }
        assertTrue(client.steps.isEmpty());
    }

    private static Step get(String uri, int status, String content) {
        return new Step("GET", uri, status, content);
    }

    private static Step post(String uri, int status, String content) {
        return new Step("POST", uri, status, content);
    }

    private static final class ScriptedClient extends HttpClientAdapter {
        private final Queue<Step> steps;

        private ScriptedClient(Step... steps) {
            super(AUTHORIZE);
            this.steps = new ArrayDeque<>(Arrays.asList(steps));
        }

        @Override
        public CloseableHttpResponse execute(HttpRequestBase request) throws IOException {
            Step step = steps.poll();
            assertNotNull("Unexpected HTTP request", step);
            assertEquals(step.method, request.getMethod());
            assertEquals(step.uri, request.getURI().toString());
            if ("POST".equals(step.method)) {
                assertEquals(Arrays.asList(
                                new BasicNameValuePair("UserName", USERID),
                                new BasicNameValuePair("Password", PASSWORD),
                                new BasicNameValuePair("AuthMethod", "FormsAuthentication"),
                                new BasicNameValuePair("Flow", "value&state")),
                        URLEncodedUtils.parse(((HttpEntityEnclosingRequestBase) request).getEntity()));
            }
            return step.response;
        }
    }

    private static final class Step {
        private final String method;
        private final String uri;
        private final StubResponse response;

        private Step(String method, String uri, int status, String content) {
            this.method = method;
            this.uri = uri;
            response = new StubResponse(status);
            if (status == 200) {
                response.setEntity(new StringEntity(content, ContentType.TEXT_HTML));
            } else {
                response.addHeader("Location", content);
            }
        }
    }

    private static final class StubResponse extends BasicHttpResponse implements CloseableHttpResponse {
        private StubResponse(int status) {
            super(HttpVersion.HTTP_1_1, status, null);
        }

        @Override
        public void close() {
        }
    }
}

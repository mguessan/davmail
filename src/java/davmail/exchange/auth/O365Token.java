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
import davmail.exception.DavMailException;
import davmail.exchange.NetworkDownException;
import davmail.http.HttpClientAdapter;
import davmail.http.request.RestRequest;
import davmail.util.IOUtil;
import davmail.util.StringEncryptor;
import org.apache.http.Consts;
import org.apache.http.NameValuePair;
import org.apache.http.client.entity.UrlEncodedFormEntity;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.message.BasicNameValuePair;
import org.apache.log4j.Logger;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import java.io.IOException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Date;

/**
 * O365 token wrapper
 */
public class O365Token {

    protected static final Logger LOGGER = Logger.getLogger(O365Token.class);

    private String clientId;
    private final String tokenUrl;
    private final boolean adfs;
    private final String password;
    private String redirectUri;
    private String username;
    private String expectedUsername;
    private String refreshToken;
    private String accessToken;
    private long expiresOn;

    public O365Token(String tenantId, String clientId, String redirectUri, String password) {
        this.clientId = clientId;
        this.redirectUri = redirectUri;
        this.tokenUrl = buildTokenUrl(tenantId);
        this.adfs = AdfsOAuthAuthenticator.isAdfsTenant(tenantId);
        this.password = password;
    }

    public O365Token(String tenantId, String clientId, String redirectUri, String code, String password) throws IOException {
        this(tenantId, clientId, redirectUri, password);
        exchangeCode(code);
    }

    private void exchangeCode(String code) throws IOException {
        ArrayList<NameValuePair> parameters = new ArrayList<>();
        parameters.add(new BasicNameValuePair("grant_type", "authorization_code"));
        parameters.add(new BasicNameValuePair("code", code));
        parameters.add(new BasicNameValuePair("redirect_uri", redirectUri));
        parameters.add(new BasicNameValuePair("client_id", clientId));

        RestRequest tokenRequest = new RestRequest(tokenUrl, new UrlEncodedFormEntity(parameters, Consts.UTF_8));

        String origin = Settings.getProperty("davmail.oauth.refreshTokenOrigin");
        if (origin != null && !origin.isEmpty()) {
            tokenRequest.setRequestHeader("Origin", origin);
        }

        LOGGER.debug("Obtain token for clientId: " + clientId + " redirectUri: " + redirectUri + " tokenUrl: " + tokenUrl);
        executeRequest(tokenRequest);
    }

    protected O365Token(String tenantId, String clientId, O365DeviceCodeAuthenticator.DeviceCode code, String password) throws IOException {
        this.clientId = clientId;
        this.tokenUrl = buildTokenUrl(tenantId);
        this.adfs = AdfsOAuthAuthenticator.isAdfsTenant(tenantId);
        this.password = password;

        ArrayList<NameValuePair> parameters = new ArrayList<>();
        parameters.add(new BasicNameValuePair("grant_type", "urn:ietf:params:oauth:grant-type:device_code"));
        parameters.add(new BasicNameValuePair("code", code.getDeviceCode()));
        parameters.add(new BasicNameValuePair("redirect_uri", redirectUri));
        parameters.add(new BasicNameValuePair("client_id", clientId));
        RestRequest tokenRequest = new RestRequest(tokenUrl, new UrlEncodedFormEntity(parameters, Consts.UTF_8));

        executeRequest(tokenRequest);
    }

    protected String buildTokenUrl(String tenantId) {
        boolean oidc = Settings.getBooleanProperty("davmail.enableOidc", Settings.isGraphEnabled());
        return Settings.getO365LoginUrl() + O365Authenticator.oauthEndpointPath(tenantId, oidc) + "token";
    }


    public String getUsername() {
        return username;
    }

    public void setJsonToken(JSONObject jsonToken) throws IOException {
        String scope;
        try {
            final Object error = jsonToken.opt("error");
            if (error != null) {
                if (error.equals("slow_down"))
                    throw new O365SlowDown();

                if (error.equals("authorization_pending"))
                    throw new O365AuthorizationPending();

                if (!adfs && error.equals("invalid_grant")) {
                    if (Settings.getProperty("davmail.oauth.scope") == null) {
                        LOGGER.warn("received invalid grant and scope is not set, if this is a live.com account please set davmail.oauth.scope=openid profile offline_access Mail.ReadWrite");
                        Settings.setProperty("davmail.oauth.scope", "openid profile offline_access Mail.ReadWrite");
                    }

                    if ("openid profile offline_access Mail.ReadWrite".equals(Settings.getProperty("davmail.oauth.scope"))
                            && !Settings.isGraphEnabled()) {
                        LOGGER.warn("received invalid grant and graph is disabled, if this is a live.com account please set davmail.enableGraph=true");
                    }
                }

                throw new DavMailAuthenticationException("LOG_MESSAGE", jsonToken.optString("error") + " " + jsonToken.optString("error_description"));
            }
            scope = jsonToken.optString("scope", null);
            LOGGER.debug("Obtained token for scopes: " + scope);

            if (adfs) {
                setAdfsTokens(jsonToken, scope);
                return;
            }

            if (Settings.isGraphEnabled() && scope != null && !scope.contains("Mail.ReadWrite")) {
                throw new DavMailAuthenticationException("LOG_MESSAGE", "Received a token without Mail.ReadWrite for a graph session");
            }
            accessToken = jsonToken.getString("access_token");
            refreshToken = jsonToken.getString("refresh_token");
            expiresOn = readTokenExpiry(jsonToken);
            username = readTokenUsername(readIdTokenClaims(jsonToken.optString("id_token")), accessToken);

            // check token compatibility
            if (Settings.isGraphEnabled()) {
                // Graph token required
                if (scope != null && (!scope.contains("Mail.ReadWrite") || scope.contains(Settings.getOutlookUrl()))) {
                    Settings.storeRefreshToken(username, "");
                    throw new IOException("Found EWS stored token, incompatible with Graph API");
                }
            } else {
                // EWS token required
                if (scope != null && !scope.contains("EWS")) {
                    // clear token
                    Settings.storeRefreshToken(username, "");
                    throw new IOException("Found Graph stored token, incompatible with EWS");
                }
            }


        } catch (JSONException e) {
            throw new DavMailException("LOG_MESSAGE", "Exception parsing token "+e.getMessage(), e);
        }
    }

    private static long readTokenExpiry(JSONObject jsonToken) {
        // The response reports timestamps and durations in seconds.
        long expiry = jsonToken.optLong("expires_on") * 1000;
        if (expiry > 0) {
            LOGGER.debug("Access token expires " + new Date(expiry));
        } else {
            long expiresIn = jsonToken.optLong("expires_in") * 1000;
            if (expiresIn > 0) {
                expiry = System.currentTimeMillis() + expiresIn;
            }
        }
        return expiry;
    }

    private void setAdfsTokens(JSONObject jsonToken, String scope) throws JSONException, DavMailAuthenticationException {
        String receivedAccessToken = jsonToken.getString("access_token");
        checkAdfsTokenScope(scope, receivedAccessToken);
        JSONObject idClaims = readIdTokenClaims(jsonToken.optString("id_token"));
        String receivedUsername = expectedUsername == null
                ? readTokenUsername(idClaims, receivedAccessToken)
                : verifyAdfsUsername(idClaims, receivedAccessToken);
        boolean keepRefreshToken = refreshToken != null && !refreshToken.isEmpty() && jsonToken.isNull("refresh_token");
        String receivedRefreshToken = keepRefreshToken ? refreshToken : jsonToken.getString("refresh_token");
        long receivedExpiry = readTokenExpiry(jsonToken);

        accessToken = receivedAccessToken;
        refreshToken = receivedRefreshToken;
        username = receivedUsername;
        expiresOn = receivedExpiry;
    }

    private static void checkAdfsTokenScope(String scope, String bearer) throws JSONException, DavMailAuthenticationException {
        if (scope == null) {
            return;
        }
        if (Settings.isGraphEnabled()) {
            if (!scope.contains("Mail.ReadWrite") || scope.contains(Settings.getOutlookUrl())) {
                throw new DavMailAuthenticationException("LOG_MESSAGE", "AD FS did not return a compatible Graph token");
            }
            return;
        }

        // Exchange on-premises can issue EWS permissions in the access token's scp claim.
        if (!hasAdfsEwsScope(scope) && !(hasOnlyOidcScopes(scope) && bearer.contains(".")
                && hasAdfsEwsScope(readTokenClaims(bearer).opt("scp")))) {
            throw new DavMailAuthenticationException("LOG_MESSAGE", "AD FS did not return a token with EWS.AccessAsUser.All");
        }
    }

    private static boolean hasAdfsEwsScope(Object scopes) {
        String resource = Settings.getOutlookUrl();
        String prefix = resource.endsWith("/") ? resource : resource + "/";
        if (scopes instanceof String) {
            for (String scope : ((String) scopes).split("\\s+")) {
                if (isAdfsEwsScope(scope, prefix)) {
                    return true;
                }
            }
        } else if (scopes instanceof JSONArray) {
            JSONArray scopeValues = (JSONArray) scopes;
            for (int index = 0; index < scopeValues.length(); index++) {
                Object scope = scopeValues.opt(index);
                if (scope instanceof String && isAdfsEwsScope((String) scope, prefix)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isAdfsEwsScope(String scope, String resourcePrefix) {
        String permission = "EWS.AccessAsUser.All";
        return permission.equals(scope) || (scope.startsWith(resourcePrefix)
                && permission.equals(scope.substring(resourcePrefix.length()).replaceFirst("^/+", "")));
    }

    private static boolean hasOnlyOidcScopes(String scopes) {
        for (String scope : scopes.trim().split("\\s+")) {
            switch (scope) {
                case "openid":
                case "profile":
                case "offline_access":
                case "email":
                case "address":
                case "phone":
                case "allatclaims":
                    break;
                default:
                    return false;
            }
        }
        return true;
    }

    private String verifyAdfsUsername(JSONObject idClaims, String bearer) throws JSONException, DavMailAuthenticationException {
        if (matchesAdfsUsername(idClaims)) {
            return expectedUsername;
        }
        JSONObject accessClaims = bearer.contains(".") ? readTokenClaims(bearer) : null;
        if (matchesAdfsUsername(accessClaims)) {
            return expectedUsername;
        }
        // A refresh can omit identity claims once this token's mailbox has been verified.
        if (expectedUsername.equals(username) && !hasAdfsUsername(idClaims) && !hasAdfsUsername(accessClaims)) {
            return username;
        }
        throw new DavMailAuthenticationException("LOG_MESSAGE", "AD FS did not return a username claim matching " + expectedUsername);
    }

    private boolean matchesAdfsUsername(JSONObject claims) {
        return claims != null && (expectedUsername.equalsIgnoreCase(firstNonemptyClaim(claims, "unique_name"))
                || expectedUsername.equalsIgnoreCase(firstNonemptyClaim(claims, "preferred_username"))
                || expectedUsername.equalsIgnoreCase(firstNonemptyClaim(claims, "upn")));
    }

    private static boolean hasAdfsUsername(JSONObject claims) {
        return claims != null && firstNonemptyClaim(claims, "unique_name", "preferred_username", "upn") != null;
    }

    private static JSONObject readIdTokenClaims(String idToken) {
        if (idToken != null && idToken.contains(".")) {
            try {
                return readTokenClaims(idToken);
            } catch (JSONException e) {
                LOGGER.warn("Invalid id_token " + e.getMessage(), e);
            }
        }
        return null;
    }

    private String readTokenUsername(JSONObject idClaims, String bearer) throws JSONException, DavMailAuthenticationException {
        String tokenUsername = username;
        String upn = null;
        if (idClaims != null) {
            if (adfs) {
                String idUsername = firstNonemptyClaim(idClaims, "unique_name", "preferred_username");
                if (idUsername != null) {
                    tokenUsername = idUsername;
                }
                upn = firstNonemptyClaim(idClaims, "upn");
            } else if ("https://login.live.com".equals(idClaims.optString("iss"))) {
                tokenUsername = idClaims.optString("email", null);
            } else {
                tokenUsername = idClaims.optString("unique_name", null);
                if (tokenUsername == null) {
                    tokenUsername = idClaims.optString("preferred_username");
                }
                final String liveDotCom = "live.com#";
                if (tokenUsername != null && tokenUsername.startsWith(liveDotCom)) {
                    tokenUsername = tokenUsername.substring(liveDotCom.length());
                }
            }
        }
        if (tokenUsername == null && bearer.contains(".")) {
            JSONObject claims = readTokenClaims(bearer);
            if (adfs) {
                tokenUsername = firstNonemptyClaim(claims, "unique_name");
                if (upn == null) {
                    upn = firstNonemptyClaim(claims, "upn");
                }
            } else {
                tokenUsername = claims.getString("unique_name");
            }
        }
        if (adfs && tokenUsername == null) {
            if (upn == null) {
                throw new DavMailAuthenticationException("LOG_MESSAGE", "AD FS did not return a username claim.");
            }
            return upn;
        }
        return tokenUsername;
    }

    private static JSONObject readTokenClaims(String token) throws JSONException {
        int payloadStart = token.indexOf('.') + 1;
        int payloadEnd = token.lastIndexOf('.');
        if (payloadEnd <= payloadStart) {
            throw new JSONException("Invalid JWT payload.");
        }
        JSONObject claims = new JSONObject(IOUtil.decodeBase64AsString(token.substring(payloadStart, payloadEnd)));
        LOGGER.debug("Token: " + claims);
        return claims;
    }

    private static String firstNonemptyClaim(JSONObject claims, String... names) {
        for (String name : names) {
            Object value = claims.opt(name);
            if (value instanceof String && !((String) value).isEmpty()) {
                return (String) value;
            }
        }
        return null;
    }

    public void setClientId(String clientId) {
        this.clientId = clientId;
    }

    public void setRedirectUri(String redirectUri) {
        this.redirectUri = redirectUri;
    }

    public String getAccessToken() throws IOException {
        // detect expiration and refresh token
        if (isTokenExpired()) {
            LOGGER.debug("Access token expires soon, trying to refresh it");
            refreshToken();
        }
        //LOGGER.debug("Access token for " + username + " expires in " + (expiresOn - System.currentTimeMillis()) / 60000 + " minutes");
        return accessToken;
    }

    private boolean isTokenExpired() {
        return System.currentTimeMillis() > (expiresOn - 60000);
    }

    public void setAccessToken(String accessToken) {
        this.accessToken = accessToken;
        // assume this token is not expired
        expiresOn = System.currentTimeMillis() + 1000 * 60 * 60;
    }

    public void setRefreshToken(String refreshToken) {
        this.refreshToken = refreshToken;
    }

    public String getRefreshToken() {
        return refreshToken;
    }

    RestRequest buildRefreshRequest() {
        ArrayList<NameValuePair> parameters = new ArrayList<>();
        parameters.add(new BasicNameValuePair("grant_type", "refresh_token"));
        parameters.add(new BasicNameValuePair("refresh_token", refreshToken));
        parameters.add(new BasicNameValuePair("redirect_uri", redirectUri));
        parameters.add(new BasicNameValuePair("client_id", clientId));

        // AD FS uses an explicit resource regardless of whether the request uses OIDC scopes.
        if (adfs || !Settings.getBooleanProperty("davmail.enableOidc", Settings.isGraphEnabled())) {
            parameters.add(new BasicNameValuePair("resource", Settings.isGraphEnabled() ? Settings.getGraphUrl() : Settings.getOutlookUrl()));
        }

        RestRequest tokenRequest = new RestRequest(tokenUrl, new UrlEncodedFormEntity(parameters, Consts.UTF_8));

        String origin = Settings.getProperty("davmail.oauth.refreshTokenOrigin");
        if (origin != null && !origin.isEmpty()) {
            tokenRequest.setRequestHeader("Origin", origin);
        }

        return tokenRequest;
    }

    public void refreshToken() throws IOException {
        try {
            executeRequest(buildRefreshRequest());
        } catch (UnknownHostException e) {
            // unknown host on refresh means network is down
            LOGGER.debug("refresh token failed " + e.getMessage());
            throw e;
        }

        // persist provided new refresh token
        persistToken();
    }

    private void executeRequest(RestRequest tokenMethod) throws IOException {
        // do not keep login connections open (no pooling)
        try (
                HttpClientAdapter httpClientAdapter = new HttpClientAdapter(tokenUrl);
                CloseableHttpResponse response = httpClientAdapter.execute(tokenMethod)
        ) {
            setJsonToken(tokenMethod.handleResponse(response));
        }
    }

    static O365Token build(String tenantId, String clientId, String redirectUri, String code, String password) throws IOException {
        return build(tenantId, clientId, redirectUri, code, password, null);
    }

    static O365Token build(String tenantId, String clientId, String redirectUri, String code, String password,
                           String expectedUsername) throws IOException {
        O365Token token = new O365Token(tenantId, clientId, redirectUri, password);
        token.expectedUsername = expectedUsername;
        token.exchangeCode(code);
        token.persistToken();
        return token;
    }

    static O365Token build(String tenantId, String clientId, O365DeviceCodeAuthenticator.DeviceCode code, String password) throws IOException {
        O365Token token = new O365Token(tenantId, clientId, code, password);
        token.persistToken();
        return token;
    }

    static O365Token load(String tenantId, String clientId, String redirectUri, String username, String password) throws UnknownHostException {
        return load(tenantId, clientId, redirectUri, username, password, false);
    }

    static O365Token load(String tenantId, String clientId, String redirectUri, String username, String password,
                          boolean verifyUsername) throws UnknownHostException {
        O365Token token = null;
        if (Settings.getBooleanProperty("davmail.oauth.persistToken", true)) {
            String encryptedRefreshToken = Settings.loadRefreshToken(username);
            if (encryptedRefreshToken != null) {
                String refreshToken;
                try {
                    refreshToken = decryptToken(encryptedRefreshToken, password);
                    LOGGER.debug("Loaded stored token for " + username);
                    O365Token localToken = new O365Token(tenantId, clientId, redirectUri, password);
                    if (verifyUsername) {
                        localToken.expectedUsername = username;
                    }

                    localToken.setRefreshToken(refreshToken);
                    localToken.refreshToken();
                    LOGGER.debug("Authenticated user " + localToken.getUsername() + " from stored token");
                    token = localToken;

                } catch (UnknownHostException e) {
                    // network down, rethrow to avoid invalidating this token
                    throw e;
                } catch (IOException e) {
                    LOGGER.error("refresh token failed " + e.getMessage());
                }
            }
        }
        return token;
    }

    private void persistToken() throws IOException {
        if (Settings.getBooleanProperty("davmail.oauth.persistToken", true)) {
            if (password == null || password.isEmpty()) {
                // no password provided, store token unencrypted
                Settings.storeRefreshToken(username, refreshToken);
            } else {
                Settings.storeRefreshToken(username, O365Token.encryptToken(refreshToken, password));
            }
        }
    }

    private static String decryptToken(String encryptedRefreshToken, String password) throws IOException {
        return new StringEncryptor(password).decryptString(encryptedRefreshToken);
    }

    private static String encryptToken(String refreshToken, String password) throws IOException {
        return new StringEncryptor(password).encryptString(refreshToken);
    }
}

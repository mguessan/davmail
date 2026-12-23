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

package davmail.http;

import davmail.AbstractDavMailTestCase;
import davmail.Settings;
import davmail.exchange.auth.O365Authenticator;
import davmail.http.request.GetRequest;
import org.apache.http.Header;
import org.apache.http.HttpStatus;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.log4j.Level;

import java.io.IOException;

public class TestO365Authentication extends AbstractDavMailTestCase {
    public void testOktaUser() throws IOException {
        // common DavMail client id
        String clientId = Settings.getProperty("davmail.oauth.clientId", "facd6cff-a294-4415-b59f-c5b01937d7bd");
        // standard native app redirectUri
        String redirectUri = Settings.getProperty("davmail.oauth.redirectUri", "https://localhost/common/oauth2/nativeclient");
        String oktaUserName = Settings.getProperty("davmail.okta.username");

        String url = new O365Authenticator().buildAuthorizeUrl(oktaUserName.substring(oktaUserName.indexOf('@') + 1), clientId, redirectUri, oktaUserName);

        try (HttpClientAdapter httpClientAdapter = new HttpClientAdapter(url, oktaUserName, "fake", true)) {
            System.out.println("Get " + url);
            GetRequest getRequest = new GetRequest(url);
            String responseString = httpClientAdapter.executeGetRequest(getRequest);
            assertEquals(HttpStatus.SC_OK, getRequest.getStatusCode());
            assertNotNull(responseString);
            System.out.println(responseString);
        }
    }

    public void testEdgeUserAgent() throws IOException {
        //Settings.setLoggingLevel("org.apache.http", Level.DEBUG);
        Settings.setLoggingLevel("org.apache.http.wire", Level.DEBUG);

        String edgeUserAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/52.0.2743.116 Safari/537.36 Edge/15.15063";

        // common DavMail client id
        String clientId = Settings.getProperty("davmail.oauth.clientId", "facd6cff-a294-4415-b59f-c5b01937d7bd");
        // standard native app redirectUri
        String redirectUri = Settings.getProperty("davmail.oauth.redirectUri", "https://localhost/common/oauth2/nativeclient");
        String oktaUserName = Settings.getProperty("davmail.okta.username");

        String url = new O365Authenticator().buildAuthorizeUrl(oktaUserName.substring(oktaUserName.indexOf('@') + 1), clientId, redirectUri, oktaUserName);

        try (HttpClientAdapter httpClientAdapter = new HttpClientAdapter(url, oktaUserName, "fake", true){
            public String getUserAgent() {
                return edgeUserAgent;
            }
        }) {
            GetRequest getRequest = new GetRequest(url);
            try (CloseableHttpResponse response = httpClientAdapter.execute(getRequest)) {
                String responseBodyAsString = getRequest.handleResponse(response);
                for (Header header:response.getAllHeaders()) {
                    System.out.println(header.getName()+": "+header.getValue());
                }
                assertEquals(HttpStatus.SC_OK, getRequest.getStatusCode());
                assertNotNull(responseBodyAsString);
                System.out.println(responseBodyAsString);
            }
        }

    }

    public void testO365Authenticator() throws IOException {
        Settings.setLoggingLevel("org.apache.http.wire", Level.DEBUG);

        O365Authenticator o365Authenticator = new O365Authenticator();
        o365Authenticator.setUsername(Settings.getProperty("davmail.okta.username"));
        o365Authenticator.setPassword("fake");
        o365Authenticator.authenticate();
    }
}

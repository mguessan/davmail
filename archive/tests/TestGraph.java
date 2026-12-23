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

package davmail.exchange;

import davmail.AbstractDavMailTestCase;
import davmail.Settings;
import davmail.exchange.auth.O365Authenticator;
import davmail.exchange.auth.O365InteractiveAuthenticator;
import davmail.exchange.auth.O365Token;
import davmail.exchange.ews.Field;
import davmail.exchange.ews.FieldURI;
import davmail.exchange.graph.GraphField;
import davmail.http.HttpClientAdapter;
import davmail.util.IOUtil;
import org.apache.http.Header;
import org.apache.http.HttpResponse;
import org.apache.http.client.ResponseHandler;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.utils.URIBuilder;
import org.codehaus.jettison.json.JSONArray;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import javax.mail.MessagingException;
import javax.mail.internet.MimeMessage;
import javax.mail.util.SharedByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.GZIPInputStream;



/**
 * https://github.com/Lauragra/LauragraRepo0310215424/blob/master/LauragraDocset0310215424/api-reference/beta/resources/extended-properties-overview.md
 *
 */
public class TestGraph extends AbstractDavMailTestCase {
    protected static final Set<String> IMAP_MESSAGE_ATTRIBUTES = new HashSet<>();

    static {
        IMAP_MESSAGE_ATTRIBUTES.add("permanenturl");
        IMAP_MESSAGE_ATTRIBUTES.add("urlcompname");
        IMAP_MESSAGE_ATTRIBUTES.add("uid");
        IMAP_MESSAGE_ATTRIBUTES.add("messageSize");
        IMAP_MESSAGE_ATTRIBUTES.add("imapUid");
        IMAP_MESSAGE_ATTRIBUTES.add("junk");
        IMAP_MESSAGE_ATTRIBUTES.add("flagStatus");
        IMAP_MESSAGE_ATTRIBUTES.add("messageFlags");
        IMAP_MESSAGE_ATTRIBUTES.add("lastVerbExecuted");
        IMAP_MESSAGE_ATTRIBUTES.add("read");
        IMAP_MESSAGE_ATTRIBUTES.add("deleted");
        IMAP_MESSAGE_ATTRIBUTES.add("date");
        IMAP_MESSAGE_ATTRIBUTES.add("lastmodified");
        // OSX IMAP requests content-class
        IMAP_MESSAGE_ATTRIBUTES.add("contentclass");
        IMAP_MESSAGE_ATTRIBUTES.add("keywords");
    }

    private static final String JSON_CONTENT_TYPE = "application/json";

    static class JsonResponseHandler implements ResponseHandler<JSONObject> {
        @Override
        public JSONObject handleResponse(HttpResponse response) throws IOException {
            JSONObject jsonResponse;
            Header contentTypeHeader = response.getFirstHeader("Content-Type");
            if (contentTypeHeader != null && contentTypeHeader.getValue().startsWith(JSON_CONTENT_TYPE)) {
                try (InputStream inputStream = response.getEntity().getContent()) {
                    if (HttpClientAdapter.isGzipEncoded(response)) {
                        jsonResponse = new JSONObject(new String(IOUtil.readFully((new GZIPInputStream(inputStream))), StandardCharsets.UTF_8));
                    } else {
                        jsonResponse = new JSONObject(new String(IOUtil.readFully(inputStream), StandardCharsets.UTF_8));
                    }
                } catch (JSONException e) {
                    throw new IOException(e.getMessage(), e);
                }
            } else {
                String stringResponse;
                try (InputStream inputStream = response.getEntity().getContent()) {
                    if (HttpClientAdapter.isGzipEncoded(response)) {
                        stringResponse = new String(IOUtil.readFully((new GZIPInputStream(inputStream))), StandardCharsets.UTF_8);
                    } else {
                        stringResponse = new String(IOUtil.readFully(inputStream), StandardCharsets.UTF_8);
                    }
                    return new JSONObject().put("response", stringResponse);
                } catch (JSONException e) {
                    throw new IOException("Invalid response content");
                }
                //throw new IOException("Invalid response content");
            }
            return jsonResponse;
        }
    }

    public void testO365Authenticator() throws IOException, URISyntaxException, JSONException, MessagingException {
        Settings.setProperty("davmail.oauth.clientId", "d3590ed6-52b3-4102-aeff-aad2292ab01c");
        Settings.setProperty("davmail.oauth.redirectUri", "urn:ietf:wg:oauth:2.0:oob");
        Settings.setProperty("davmail.enableGraph", "true");

        /*
        davmail.exchange.auth.O365Authenticator authenticator = new O365Authenticator();
        authenticator.setUsername(username);
        authenticator.setPassword(password);
        authenticator.authenticate();
*/
        davmail.exchange.auth.O365InteractiveAuthenticator authenticator = new O365InteractiveAuthenticator();
        authenticator.setUsername("mguessan@free.fr");
        authenticator.authenticate();

        O365Token token = authenticator.getToken();

        String inboxId = null;
        String nextLink;
        JSONArray values;
        try (HttpClientAdapter httpClientAdapter = new HttpClientAdapter(authenticator.getExchangeUri(), true)) {
            URIBuilder uriBuilder = new URIBuilder("https://graph.microsoft.com")
                    .setPath("/beta/me/mailFolders");
            HttpGet httpGet = new HttpGet(uriBuilder.build());
            httpGet.setHeader("Authorization", "Bearer " + token.getAccessToken());
            try (
                    CloseableHttpResponse response = httpClientAdapter.execute(httpGet)
            ) {
                JSONObject jsonResponse = new JsonResponseHandler().handleResponse(response);
                System.out.println(jsonResponse.toString(4));
                nextLink = jsonResponse.optString("@odata.nextLink");
                values = jsonResponse.getJSONArray("value");
            }
            System.out.println(nextLink);

            // paging
            while (nextLink != null && !nextLink.isEmpty()) {
                HttpGet httpNextPage = new HttpGet(nextLink);
                httpNextPage.setHeader("Authorization", "Bearer " + token.getAccessToken());
                try (
                        CloseableHttpResponse response = httpClientAdapter.execute(httpNextPage)
                ) {
                    JSONObject jsonResponse = new JsonResponseHandler().handleResponse(response);
                    System.out.println(jsonResponse.toString(4));
                    nextLink = jsonResponse.optString("@odata.nextLink");
                    JSONArray nextPageValues = jsonResponse.getJSONArray("value");
                    for (int i = 0; i < nextPageValues.length(); i++) {
                        values.put(nextPageValues.getJSONObject(i));
                    }
                }
            }

            System.out.println("Found " + values.length() + " folders");

            for (int i = 0; i < values.length(); i++) {
                JSONObject folder = values.getJSONObject(i);
                if ("inbox".equals(folder.optString("wellKnownName"))) {
                    inboxId = folder.getString("id");
                }
            }
            System.out.println(inboxId);

            //"?$expand=singleValueExtendedProperties($filter=id eq '{id_value}')"
            FieldURI fieldURI = Field.get("uidNext");
            StringBuilder extended = new StringBuilder();
            fieldURI.appendTo(extended);
            System.out.println(extended);

            uriBuilder = new URIBuilder("https://graph.microsoft.com")
                    .setPath("/beta/me/mailFolders/" + inboxId)
                    .addParameter("$expand", "singleValueExtendedProperties($filter=id eq 'String 0x3613' or id eq 'Integer 0xe23' or id eq 'Integer 0x6751')");
            httpGet = new HttpGet(uriBuilder.build());
            // multivalues $expand=multiValueExtendedProperties($filter=id eq '{id_value}')
            httpGet.setHeader("Authorization", "Bearer " + token.getAccessToken());
            try (
                    CloseableHttpResponse response = httpClientAdapter.execute(httpGet)
            ) {
                JSONObject jsonResponse = new JsonResponseHandler().handleResponse(response);
                System.out.println(jsonResponse.toString(4));
            }

            // list messages
            values = null;
            int count = 0;
            String oContext = null;
            uriBuilder = new URIBuilder("https://graph.microsoft.com")
                    .setPath("/beta/me/mailFolders/" + inboxId + "/messages")
                    .addParameter("top", "999")
                    .addParameter("count", "true");
            httpGet = new HttpGet(uriBuilder.build());
            httpGet.setHeader("Authorization", "Bearer " + token.getAccessToken());
            try (
                    CloseableHttpResponse response = httpClientAdapter.execute(httpGet);
            ) {
                JSONObject jsonResponse = new JsonResponseHandler().handleResponse(response);
                System.out.println(jsonResponse.toString(4));
                nextLink = jsonResponse.optString("@odata.nextLink");
                count = jsonResponse.optInt("@odata.count");
                oContext = jsonResponse.optString("@odata.context");
                values = jsonResponse.getJSONArray("value");
            }

            // paging
            while (nextLink != null && !nextLink.isEmpty()) {
                HttpGet httpNextPage = new HttpGet(nextLink);
                httpNextPage.setHeader("Authorization", "Bearer " + token.getAccessToken());
                try (
                        CloseableHttpResponse response = httpClientAdapter.execute(httpNextPage);
                ) {
                    JSONObject jsonResponse = new JsonResponseHandler().handleResponse(response);
                    System.out.println(jsonResponse.toString(4));
                    nextLink = jsonResponse.optString("@odata.nextLink");
                    JSONArray nextPageValues = jsonResponse.getJSONArray("value");
                    for (int i = 0; i < nextPageValues.length(); i++) {
                        values.put(nextPageValues.getJSONObject(i));
                    }
                }
            }

            System.out.println("Found " + values.length() + " messages");

            // https://learn.microsoft.com/en-us/graph/outlook-get-mime-message
            // https://graph.microsoft.com/v1.0/me/messages/4aade2547798441eab5188a7a2436bc1/$value

            StringBuilder extendedFields = new StringBuilder();
            for (String fieldName: IMAP_MESSAGE_ATTRIBUTES) {
                Field.get(fieldName).appendTo(extendedFields);
                extendedFields.append("\r\n");
            }
            Field.get("messageheaders").appendTo(extendedFields);
            extendedFields.append("\r\n");
            Field.get("from").appendTo(extendedFields);
            extendedFields.append("\r\n");


            System.out.println(extendedFields);

            // PropertyId values may only be in one of the following formats:
            // 'MapiPropertyType namespaceGuid Name propertyName',
            // 'MapiPropertyType namespaceGuid Id propertyId' or
            // 'MapiPropertyType propertyTag'.

            uriBuilder = new URIBuilder("https://graph.microsoft.com")
                    .setPath("/beta/me/messages/" + ((JSONObject) values.get(1)).getString("id"))
                    .addParameter("$expand", "singleValueExtendedProperties($filter=" +
                            "id eq 'String 0x3613'" +
                            " or id eq 'Integer 0xe23'" +
                            " or id eq 'Integer 0x6751'" +
                            " or id eq 'SystemTime 0xe06'" +
                            " or id eq 'Binary 0xff9'" +
                            " or id eq 'Integer {00062008-0000-0000-c000-000000000046} Id 34160'" +
                            " or id eq 'String {00020386-0000-0000-c000-000000000046} Name content-class'" +
                            " or id eq 'String 0x7d'" +
                            " or id eq 'String {00020386-0000-0000-c000-000000000046} Name from'" +
                            "),multiValueExtendedProperties($filter=" +
                            "id eq 'StringArray {00020329-0000-0000-c000-000000000046} Name Keywords'" +
                            ")")
                    //.addParameter("select", "id,isRead")
            ;
            httpGet = new HttpGet(uriBuilder.build());
            httpGet.setHeader("Authorization", "Bearer " + token.getAccessToken());
            try (
                    CloseableHttpResponse response = httpClientAdapter.execute(httpGet);
            ) {
                JSONObject jsonResponse = new JsonResponseHandler().handleResponse(response);
                System.out.println(jsonResponse.toString(4));
            }

            MimeMessage mimeMessage = null;
            uriBuilder = new URIBuilder("https://graph.microsoft.com")
                    .setPath("/beta/me/messages/" + ((JSONObject) values.get(0)).getString("id") + "/$value");
            httpGet = new HttpGet(uriBuilder.build());
            httpGet.setHeader("Authorization", "Bearer " + token.getAccessToken());
            try (
                    CloseableHttpResponse response = httpClientAdapter.execute(httpGet);
            ) {
                try (InputStream inputStream = response.getEntity().getContent()) {
                    if (HttpClientAdapter.isGzipEncoded(response)) {
                        mimeMessage = new MimeMessage(null, new SharedByteArrayInputStream(IOUtil.readFully(new GZIPInputStream(inputStream))));
                    } else {
                        mimeMessage = new MimeMessage(null, new SharedByteArrayInputStream(IOUtil.readFully(inputStream)));
                    }
                } catch (MessagingException e) {
                    throw new IOException(e.getMessage(), e);
                }
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                mimeMessage.writeTo(baos);
                //System.out.println(baos.toString("UTF-8"));
            }


        }

    }

}

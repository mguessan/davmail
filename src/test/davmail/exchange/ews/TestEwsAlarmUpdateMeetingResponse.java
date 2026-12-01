/*
 * DavMail POP/IMAP/SMTP/CalDav/LDAP Exchange Gateway
 * Copyright (C) 2026  DavMail contributors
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

package davmail.exchange.ews;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import davmail.Settings;
import davmail.exchange.ExchangeSession;
import davmail.exchange.VCalendar;
import davmail.http.HttpClientAdapter;
import junit.framework.TestCase;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A reminder snooze or dismiss on a received meeting must never be sent to Exchange as a meeting response.
 * The client sends the attendee status back as it last saw it, a difference to MyResponseType
 * is not an answer in that case.
 * Uses a local mock EWS endpoint that records requests, no network access.
 */
public class TestEwsAlarmUpdateMeetingResponse extends TestCase {

    private static final String EMAIL = "attendee@example.com";
    private static final String CALENDAR = "/users/" + EMAIL + "/calendar";
    private static final String ITEM_NAME = "meeting.EML";
    private static final String ITEM_ID = "meetingItemId";

    private static final String SERVER_LAST_ACK = "20270104T080000Z";
    private static final String CLIENT_LAST_ACK = "20270104T085500Z";
    private static final String SERVER_SNOOZE_TIME = "20270104T081000Z";
    private static final String CLIENT_SNOOZE_TIME = "20270104T090000Z";

    private static final String SOAP_START = "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
            "xmlns:m=\"http://schemas.microsoft.com/exchange/services/2006/messages\" " +
            "xmlns:t=\"http://schemas.microsoft.com/exchange/services/2006/types\"><s:Body>";
    private static final String SOAP_END = "</s:Body></s:Envelope>";

    private static final String VTIMEZONE = "BEGIN:VCALENDAR\n" +
            "BEGIN:VTIMEZONE\n" +
            "TZID:W. Europe Standard Time\n" +
            "BEGIN:STANDARD\n" +
            "DTSTART:16010101T030000\n" +
            "TZOFFSETFROM:+0200\n" +
            "TZOFFSETTO:+0100\n" +
            "RRULE:FREQ=YEARLY;INTERVAL=1;BYDAY=-1SU;BYMONTH=10\n" +
            "END:STANDARD\n" +
            "BEGIN:DAYLIGHT\n" +
            "DTSTART:16010101T020000\n" +
            "TZOFFSETFROM:+0100\n" +
            "TZOFFSETTO:+0200\n" +
            "RRULE:FREQ=YEARLY;INTERVAL=1;BYDAY=-1SU;BYMONTH=3\n" +
            "END:DAYLIGHT\n" +
            "END:VTIMEZONE\n" +
            "END:VCALENDAR";

    private HttpServer server;
    private String baseUrl;
    private EwsExchangeSession session;
    private final List<String> requests = Collections.synchronizedList(new ArrayList<>());
    // owner response stored on the mock server
    private String myResponseType;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        Settings.setDefaultSettings();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                String request = new String(readAll(exchange.getRequestBody()), StandardCharsets.UTF_8);
                requests.add(request);
                respond(exchange, buildResponse(request));
            } finally {
                exchange.close();
            }
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/ews/exchange.asmx";
        session = new EwsExchangeSession(new HttpClientAdapter(baseUrl, "user", "pass", true), EMAIL) {
            @Override
            public void buildSessionInfo(URI uri) {
                email = EMAIL;
                alias = "attendee";
                currentMailboxPath = "/users/" + EMAIL;
            }

            @Override
            protected void loadVtimezone() {
                try {
                    vTimezone = new VCalendar(VTIMEZONE, EMAIL, null).getVTimezone();
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
    }

    @Override
    protected void tearDown() throws Exception {
        session.close();
        server.stop(0);
        super.tearDown();
    }

    private static byte[] readAll(InputStream is) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = is.read(buffer)) >= 0) {
            baos.write(buffer, 0, read);
        }
        return baos.toByteArray();
    }

    private static void respond(HttpExchange exchange, String body) throws IOException {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/xml; charset=utf-8");
        exchange.sendResponseHeaders(200, data.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(data);
        }
    }

    private String buildResponse(String request) {
        if (request.contains("<m:FindItem")) {
            return SOAP_START + "<m:FindItemResponse><m:ResponseMessages><m:FindItemResponseMessage ResponseClass=\"Success\">" +
                    "<m:ResponseCode>NoError</m:ResponseCode>" +
                    "<m:RootFolder TotalItemsInView=\"1\" IncludesLastItemInRange=\"true\"><t:Items>" + buildServerItem() + "</t:Items></m:RootFolder>" +
                    "</m:FindItemResponseMessage></m:ResponseMessages></m:FindItemResponse>" + SOAP_END;
        } else if (request.contains("<m:GetItem")) {
            return buildItemResponse("GetItem", buildServerItem());
        } else if (request.contains("<m:UpdateItem")) {
            return buildItemResponse("UpdateItem", "<t:CalendarItem><t:ItemId Id=\"" + ITEM_ID + "\" ChangeKey=\"ck2\"/></t:CalendarItem>");
        } else {
            // CreateItem with a meeting response returns no item
            return buildItemResponse("CreateItem", "");
        }
    }

    private static String buildItemResponse(String method, String items) {
        return SOAP_START + "<m:" + method + "Response><m:ResponseMessages><m:" + method + "ResponseMessage ResponseClass=\"Success\">" +
                "<m:ResponseCode>NoError</m:ResponseCode><m:Items>" + items + "</m:Items>" +
                "</m:" + method + "ResponseMessage></m:ResponseMessages></m:" + method + "Response>" + SOAP_END;
    }

    /**
     * Meeting as stored on the attendee copy, with reminder state from a previous dismiss.
     */
    private String buildServerItem() {
        return "<t:CalendarItem><t:ItemId Id=\"" + ITEM_ID + "\" ChangeKey=\"ck1\"/>" +
                // imapUid and etag
                buildExtendedProperty("PropertyTag=\"0xe23\" PropertyType=\"Integer\"", "1") +
                buildExtendedProperty("PropertyTag=\"0x3008\" PropertyType=\"SystemTime\"", "2027-01-04T08:00:00Z") +
                buildExtendedProperty("DistinguishedPropertySetId=\"PublicStrings\" PropertyName=\"xmozlastack\" PropertyType=\"String\"", SERVER_LAST_ACK) +
                buildExtendedProperty("DistinguishedPropertySetId=\"PublicStrings\" PropertyName=\"xmozsnoozetime\" PropertyType=\"String\"", SERVER_SNOOZE_TIME) +
                "<t:IsMeeting>true</t:IsMeeting>" +
                "<t:MyResponseType>" + myResponseType + "</t:MyResponseType>" +
                "</t:CalendarItem>";
    }

    private static String buildExtendedProperty(String fieldAttributes, String value) {
        return "<t:ExtendedProperty><t:ExtendedFieldURI " + fieldAttributes + "/><t:Value>" + value + "</t:Value></t:ExtendedProperty>";
    }

    /**
     * Meeting as sent back by the client.
     *
     * @param partstat   owner attendee status in the client copy
     * @param lastAck    X-MOZ-LASTACK value
     * @param snoozeTime X-MOZ-SNOOZE-TIME value
     */
    private static String buildClientEvent(String partstat, String lastAck, String snoozeTime) {
        return "BEGIN:VCALENDAR\n" +
                "PRODID:-//Mozilla.org/NONSGML Mozilla Calendar V1.1//EN\n" +
                "VERSION:2.0\n" +
                "BEGIN:VEVENT\n" +
                "UID:meeting-uid\n" +
                "SUMMARY:Meeting\n" +
                "DTSTART:20270104T090000Z\n" +
                "DTEND:20270104T100000Z\n" +
                "ORGANIZER;CN=Organizer:mailto:organizer@example.com\n" +
                "ATTENDEE;CN=Attendee;PARTSTAT=" + partstat + ";ROLE=REQ-PARTICIPANT:mailto:" + EMAIL + "\n" +
                "X-MOZ-LASTACK:" + lastAck + "\n" +
                "X-MOZ-SNOOZE-TIME:" + snoozeTime + "\n" +
                "BEGIN:VALARM\n" +
                "ACTION:DISPLAY\n" +
                "TRIGGER:-PT15M\n" +
                "DESCRIPTION:Reminder\n" +
                "END:VALARM\n" +
                "END:VEVENT\n" +
                "END:VCALENDAR";
    }

    private ExchangeSession.ItemResult updateEvent(String icsBody) throws IOException {
        return session.internalCreateOrUpdateEvent(CALENDAR, ITEM_NAME, "urn:content-classes:appointment", icsBody, null, null);
    }

    private List<String> getRequests(String marker) {
        List<String> result = new ArrayList<>();
        synchronized (requests) {
            for (String request : requests) {
                if (request.contains(marker)) {
                    result.add(request);
                }
            }
        }
        return result;
    }

    private void assertNoMeetingResponse() {
        for (String responseType : new String[]{"AcceptItem", "TentativelyAcceptItem", "DeclineItem"}) {
            assertTrue("unexpected " + responseType + " sent to Exchange", getRequests("<t:" + responseType).isEmpty());
        }
        assertTrue("nothing must be created on a reminder update", getRequests("<m:CreateItem").isEmpty());
    }

    private void assertReminderUpdate(String lastAck) {
        List<String> updates = getRequests("<m:UpdateItem");
        assertEquals("reminder state must be saved with a single UpdateItem", 1, updates.size());
        String update = updates.get(0);
        assertTrue("update must not notify anyone", update.contains("SendMeetingInvitationsOrCancellations=\"SendToNone\""));
        assertTrue("update must carry the new X-MOZ-LASTACK", update.contains(lastAck));
    }

    /**
     * Dismiss: only X-MOZ-LASTACK changes, the client copy still holds an old declined status.
     */
    public void testDismissWithStalePartstat() throws IOException {
        myResponseType = "Accept";
        updateEvent(buildClientEvent("DECLINED", CLIENT_LAST_ACK, SERVER_SNOOZE_TIME));
        assertNoMeetingResponse();
        assertReminderUpdate(CLIENT_LAST_ACK);
    }

    /**
     * Snooze: X-MOZ-LASTACK and X-MOZ-SNOOZE-TIME change, the client copy still holds an old declined status.
     */
    public void testSnoozeWithStalePartstat() throws IOException {
        myResponseType = "Accept";
        updateEvent(buildClientEvent("DECLINED", CLIENT_LAST_ACK, CLIENT_SNOOZE_TIME));
        assertNoMeetingResponse();
        assertReminderUpdate(CLIENT_LAST_ACK);
        assertTrue("update must carry the new X-MOZ-SNOOZE-TIME", getRequests("<m:UpdateItem").get(0).contains(CLIENT_SNOOZE_TIME));
    }

    /**
     * Snooze after the organizer updated the meeting: the server expects a new answer,
     * the accepted status in the client copy belongs to the previous version.
     */
    public void testSnoozeAfterOrganizerUpdate() throws IOException {
        myResponseType = "NoResponseReceived";
        updateEvent(buildClientEvent("ACCEPTED", CLIENT_LAST_ACK, CLIENT_SNOOZE_TIME));
        assertNoMeetingResponse();
        assertReminderUpdate(CLIENT_LAST_ACK);
    }

    /**
     * A changed attendee status without any reminder change is still an answer.
     */
    public void testAcceptSendsMeetingResponse() throws IOException {
        myResponseType = "NoResponseReceived";
        updateEvent(buildClientEvent("ACCEPTED", SERVER_LAST_ACK, SERVER_SNOOZE_TIME));
        List<String> responses = getRequests("<t:AcceptItem");
        assertEquals("accept must be sent to Exchange", 1, responses.size());
        assertTrue("accept must reference the meeting", responses.get(0).contains(ITEM_ID));
        assertTrue("accept must notify the organizer", responses.get(0).contains("MessageDisposition=\"SendAndSaveCopy\""));
        assertTrue("an answer is not an item update", getRequests("<m:UpdateItem").isEmpty());
    }

    /**
     * A decline without any reminder change is still an answer.
     */
    public void testDeclineSendsMeetingResponse() throws IOException {
        myResponseType = "Accept";
        updateEvent(buildClientEvent("DECLINED", SERVER_LAST_ACK, SERVER_SNOOZE_TIME));
        assertEquals("decline must be sent to Exchange", 1, getRequests("<t:DeclineItem").size());
        assertTrue("an answer is not an item update", getRequests("<m:UpdateItem").isEmpty());
    }
}

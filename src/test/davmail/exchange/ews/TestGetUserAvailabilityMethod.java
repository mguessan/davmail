/*
 * DavMail POP/IMAP/SMTP/CalDav/LDAP Exchange Gateway
 * Copyright (C) 2026  Mickael Guessant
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

import junit.framework.TestCase;

import java.io.IOException;
import java.io.StringWriter;

/**
 * Test GetUserAvailabilityMethod SOAP body generation.
 */
public class TestGetUserAvailabilityMethod extends TestCase {

    private String writeBody(String attendee) throws IOException {
        GetUserAvailabilityMethod method = new GetUserAvailabilityMethod(attendee, "20260101T000000Z", "20260102T000000Z", 30);
        StringWriter writer = new StringWriter();
        method.writeSoapBody(writer);
        return writer.toString();
    }

    /**
     * A plain address is written unchanged.
     */
    public void testPlainAttendee() throws IOException {
        String body = writeBody("user@corp.com");
        assertTrue(body.contains("<t:Address>user@corp.com</t:Address>"));
    }

    /**
     * Markup in the attendee value is escaped and cannot add EWS elements.
     */
    public void testAttendeeMarkupIsEscaped() throws IOException {
        String attendee = "user@corp.com</t:Address></t:Email></t:MailboxData></m:MailboxDataArray>" +
                "<t:MailboxData><t:Email><t:Address>other@corp.com</t:Address></t:Email></t:MailboxData>" +
                "<t:FreeBusyViewOptions><t:RequestedView>Detailed</t:RequestedView></t:FreeBusyViewOptions><t:Ignored>";
        String body = writeBody(attendee);

        assertFalse(body.contains("<t:RequestedView>Detailed</t:RequestedView>"));
        assertTrue(body.contains("<t:RequestedView>MergedOnly</t:RequestedView>"));
        assertEquals(1, countOccurrences(body, "<t:MailboxData>"));
        assertTrue(body.contains("<t:Address>user@corp.com&lt;/t:Address&gt;"));
    }

    /**
     * Ampersands are escaped as well.
     */
    public void testAmpersandIsEscaped() throws IOException {
        String body = writeBody("a&b@corp.com");
        assertTrue(body.contains("<t:Address>a&amp;b@corp.com</t:Address>"));
    }

    private static int countOccurrences(String text, String token) {
        int count = 0;
        int index = text.indexOf(token);
        while (index >= 0) {
            count++;
            index = text.indexOf(token, index + token.length());
        }
        return count;
    }
}

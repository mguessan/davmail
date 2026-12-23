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

package davmail.exchange.graph;

import junit.framework.TestCase;

/**
 * Test iCalendar STATUS / X-MICROSOFT-CDO-BUSYSTATUS to Graph showAs conversion.
 */
public class TestGraphConvertShowAs extends TestCase {

    public void testBusy() {
        assertEquals("busy", GraphExchangeSession.convertShowAs("CONFIRMED", "BUSY"));
    }

    public void testFree() {
        assertEquals("free", GraphExchangeSession.convertShowAs(null, "FREE"));
    }

    public void testStatusTentative() {
        assertEquals("tentative", GraphExchangeSession.convertShowAs("TENTATIVE", "BUSY"));
        assertEquals("tentative", GraphExchangeSession.convertShowAs("TENTATIVE", null));
    }

    public void testBusyStatusTentative() {
        assertEquals("tentative", GraphExchangeSession.convertShowAs(null, "TENTATIVE"));
    }

    public void testOofAndWorkingElsewhere() {
        assertEquals("oof", GraphExchangeSession.convertShowAs(null, "OOF"));
        assertEquals("workingElsewhere", GraphExchangeSession.convertShowAs(null, "WORKINGELSEWHERE"));
    }

    public void testCaseInsensitive() {
        assertEquals("busy", GraphExchangeSession.convertShowAs(null, "busy"));
    }

    /**
     * Missing or unknown values must return null, so an attendee update does not reset showAs.
     */
    public void testNoUsableValue() {
        assertNull(GraphExchangeSession.convertShowAs(null, null));
        assertNull(GraphExchangeSession.convertShowAs("CONFIRMED", null));
        assertNull(GraphExchangeSession.convertShowAs(null, "UNKNOWN"));
    }
}

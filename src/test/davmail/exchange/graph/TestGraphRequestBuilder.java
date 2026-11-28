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

package davmail.exchange.graph;

import junit.framework.TestCase;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpRequestBase;

import java.io.IOException;

public class TestGraphRequestBuilder extends TestCase {

    private static String eventGetQuery() throws IOException {
        HttpRequestBase request = new GraphRequestBuilder()
                .setMethod(HttpGet.METHOD_NAME)
                .setObjectType("events")
                .setObjectId("AAMkADExampleSeriesMasterId")
                .setSelectFields(GraphExchangeSession.EVENT_ATTRIBUTES)
                .build();
        return request.getURI().getQuery();
    }

    private static String parameter(String query, String name) {
        for (String pair : query.split("&")) {
            if (pair.startsWith(name + "=")) {
                return pair.substring(name.length() + 1);
            }
        }
        return "";
    }

    public void testEventGetSelectsExceptionOccurrences() throws IOException {
        assertTrue(parameter(eventGetQuery(), "$select").contains("exceptionOccurrences"));
    }

    public void testEventGetExpandsExceptionOccurrences() throws IOException {
        // Graph returns a contained navigation property only when it is both
        // selected and expanded in the same request
        assertTrue(parameter(eventGetQuery(), "$expand").contains("exceptionOccurrences"));
    }

    public void testEventGetKeepsMapiExpansion() throws IOException {
        assertTrue(parameter(eventGetQuery(), "$expand").contains("singleValueExtendedProperties"));
    }

    public void testEventGetDoesNotExpandCancelledOccurrences() throws IOException {
        // cancelledOccurrences only requires $select
        String query = eventGetQuery();
        assertTrue(parameter(query, "$select").contains("cancelledOccurrences"));
        assertFalse(parameter(query, "$expand").contains("cancelledOccurrences"));
    }
}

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

import davmail.Settings;
import davmail.exception.HttpNotFoundException;
import davmail.exchange.AbstractExchangeSessionTestCase;
import davmail.exchange.ExchangeSession;

import java.io.IOException;
import java.util.List;

public class TestGraphExchangeSessionFolders extends AbstractExchangeSessionTestCase {
    GraphExchangeSession graphExchangeSession = null;

    @Override
    public void setUp() throws IOException {
        if (!loaded) {
            super.setUp();
        }
        graphExchangeSession = (GraphExchangeSession) session;
    }

    public void testGetInbox() throws IOException {
        ExchangeSession.Folder folder = graphExchangeSession.internalGetFolder("inbox");
        assertNotNull(folder);

        assertNotNull(graphExchangeSession.internalGetFolder("/users/" + username + "/inbox"));
    }

    public void testGetArchive() throws IOException {
        try {
            ExchangeSession.Folder folder = graphExchangeSession.internalGetFolder("/archive");
            assertNotNull(folder);
        } catch (UnsupportedOperationException e) {
            // expected over graph, not yet supported
        }
    }

    public void testInvalidFolder() throws IOException {
        try {
            graphExchangeSession.internalGetFolder("invalid");
            fail("Should not get there");
        } catch (HttpNotFoundException e) {
            // ok
        }
    }

    public void testGetWellknown() throws IOException {
        assertNotNull(graphExchangeSession.internalGetFolder("/users/" + username + "/Drafts"));
        assertNotNull(graphExchangeSession.internalGetFolder("/users/" + username + "/Sent"));
        assertNotNull(graphExchangeSession.internalGetFolder("/users/" + username + "/Trash"));
        assertNotNull(graphExchangeSession.internalGetFolder("/users/" + username + "/Junk"));

        assertNotNull(graphExchangeSession.internalGetFolder("/users/" + username + "/Unsent Messages"));

        // test calendars and tasks folders special use case
        assertNotNull(graphExchangeSession.internalGetFolder("/users/"+username+"/calendar"));
        assertNotNull(graphExchangeSession.internalGetFolder("/users/"+username+"/tasks"));

    }

    /**
     * A folder loaded from a shared mailbox must keep its mailbox.
     */
    public void testGetSharedMailboxFolderKeepsMailbox() throws IOException {
        String sharedMailbox = Settings.getProperty("davmail.shared");
        if (sharedMailbox == null || sharedMailbox.isEmpty()) {
            System.out.println("davmail.shared not set, skipping shared mailbox test");
            return;
        }

        GraphExchangeSession.Folder folder = graphExchangeSession.internalGetFolder("/users/" + sharedMailbox + "/Inbox");
        assertNotNull(folder);
        assertEquals(sharedMailbox, folder.folderId.mailbox);

        // fails on shared mailbox if folder id has no mailbox
        assertNotNull(graphExchangeSession.getDeltaLink(folder.folderId));
    }

    public void testGetSubFolders() throws IOException {
        List<ExchangeSession.Folder> folders = graphExchangeSession.getSubFolders("/users/"+username, null, true);
        for (ExchangeSession.Folder folder:folders) {
            System.out.println(folder.folderPath+" "+folder.uidNext+" "+folder.folderClass);
        }
    }

    public void testGetSubFoldersCondition() throws IOException {
        String folderName = "test";

        for (ExchangeSession.Folder folder:graphExchangeSession.getSubFolders("/users/"+username, null, true)) {
            System.out.println(folder.folderPath+" "+folder.uidNext+" "+folder.folderClass);
        }

        System.out.println("*** Startswith "+folderName);
        for (ExchangeSession.Folder folder:graphExchangeSession.getSubFolders("/users/"+username, graphExchangeSession.startsWith("displayname", folderName), true)) {
            System.out.println(folder.folderPath+" "+folder.uidNext+" "+folder.folderClass);
        }
        System.out.println("*** Equals "+folderName);
        for (ExchangeSession.Folder folder:graphExchangeSession.getSubFolders("/users/"+username, graphExchangeSession.isEqualTo("displayname", folderName), true)) {
            System.out.println(folder.folderPath+" "+folder.uidNext+" "+folder.folderClass);
        }
    }

    public void testGetSubFoldersConditionFolderClass() throws IOException {
        for (ExchangeSession.Folder folder:graphExchangeSession.getSubFolders("/users/"+username, graphExchangeSession.isEqualTo("folderclass", "IPF.Note"), false)) {
            System.out.println(folder.folderPath+" "+folder.uidNext+" "+folder.folderClass);
        }
    }

    public void testIsMailCalendar() throws IOException {
        assertTrue(graphExchangeSession.isMainCalendar("/users/"+username+"/calendar"));
        assertFalse(graphExchangeSession.isMainCalendar("/users/"+username+"/calendar/justatest"));
    }

}

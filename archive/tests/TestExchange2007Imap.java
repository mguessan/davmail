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

package davmail.imap;

import davmail.AbstractExchange2007TestCase;
import davmail.DavGateway;
import davmail.Settings;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Socket;

public class TestExchange2007Imap extends AbstractExchange2007TestCase {

    Socket clientSocket = null;
    BufferedWriter socketWriter;
    BufferedReader socketReader;

    @Override
    public void setUp() throws IOException {
        super.setUp();
        if (url == null) {
            url = "https://" + server + "/EWS/Exchange.asmx";
            Settings.setProperty("davmail.url", url);

            //Settings.setProperty("davmail.defaultDomain", "company");
            // start gateway
            DavGateway.start();
        }
    }

    protected void writeLine(String line) throws IOException {
        socketWriter.write(line);
        socketWriter.newLine();
        socketWriter.flush();
    }

    public void testAuthentication() throws IOException {
        //enableWireDebugLogging();

        clientSocket = new Socket("localhost", Settings.getIntProperty("davmail.imapPort"));
        socketWriter = new BufferedWriter(new OutputStreamWriter(clientSocket.getOutputStream()));
        socketReader = new BufferedReader(new InputStreamReader(clientSocket.getInputStream()));

        String banner = socketReader.readLine();
        assertNotNull(banner);

        writeLine(". LOGIN " + (domain + "\\" + username).replaceAll("\\\\", "\\\\\\\\") + ' ' + password);
        assertEquals(". OK Authenticated", socketReader.readLine());

        writeLine(". LOGOUT");
        assertEquals("* BYE Closing connection", socketReader.readLine());
        clientSocket.close();
    }
}

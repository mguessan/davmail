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

import java.io.IOException;

public class TestExchangeSessionModes extends AbstractDavMailTestCase {
    public void setUp() throws IOException {
        super.setUp();
        Settings.setDefaultSettings();
    }

    public void testDefaultExchangeSessionMode() throws IOException {
        session = ExchangeSessionFactory.getInstance(Settings.getProperty("davmail.url"), Settings.getProperty("davmail.username"), Settings.getProperty("davmail.password"));
    }

    public void testO365EWSExchangeSessionMode() throws IOException {
        Settings.setProperty("davmail.mode", "O365EWS");
        session = ExchangeSessionFactory.getInstance(Settings.getProperty("davmail.url"), Settings.getProperty("davmail.username"), Settings.getProperty("davmail.password"));
        session.getFolder("INBOX");
    }

    public void testO365GraphExchangeSessionMode() throws IOException {
        Settings.setProperty("davmail.mode", "O365Graph");
        session = ExchangeSessionFactory.getInstance(Settings.getProperty("davmail.url"), Settings.getProperty("davmail.username"), Settings.getProperty("davmail.password"));

        session.getFolder("INBOX");
    }

    public void testExchangeEWSExchangeSessionMode() throws IOException {
        // https://learn.microsoft.com/en-us/exchange/plan-and-deploy/post-installation-tasks/security-best-practices/exchange-extended-protection
        String url = "https://"+Settings.getProperty("davmail.exchange2007.server")+"/EWS/Exchange.asmx";
        Settings.setProperty("davmail.server.certificate.hash", Settings.getProperty("davmail.exchange2007.server.certificate.hash"));
        Settings.setProperty("davmail.mode", "ExchangeEWS");
        Settings.setProperty("davmail.url", url);

        Settings.setProperty("davmail.enableJcifs", "false");

        session = ExchangeSessionFactory.getInstance(Settings.getProperty("davmail.url"), Settings.getProperty("davmail.exchange2007.username"), Settings.getProperty("davmail.exchange2007.password"));
        session.getFolder("INBOX");
    }

    public void testExchangeWebDavExchangeSessionMode() throws IOException {
        String url = "https://"+Settings.getProperty("davmail.exchange2007.server")+"/OWA";
        Settings.setProperty("davmail.mode", "ExchangeWebDav");
        Settings.setProperty("davmail.url", url);
        session = ExchangeSessionFactory.getInstance(Settings.getProperty("davmail.url"), Settings.getProperty("davmail.exchange2007.username"), Settings.getProperty("davmail.exchange2007.password"));
        session.getFolder("INBOX");
    }
}

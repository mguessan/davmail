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
package davmail.exchange.ews;

import davmail.Settings;
import davmail.exception.DavMailException;
import davmail.exchange.AbstractExchangeSessionTestCase;
import davmail.exchange.ExchangeSession;

import javax.mail.Folder;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Webdav specific unit tests
 */
@SuppressWarnings({"UseOfSystemOutOrSystemErr"})
public class TestEwsExchangeSession extends AbstractExchangeSessionTestCase {
    EwsExchangeSession ewsSession;

    public void setUp() throws IOException {
        super.setUp();
        ewsSession = ((EwsExchangeSession) session);
    }

    public void testResolveNames() throws IOException {
        ResolveNamesMethod resolveNamesMethod = new ResolveNamesMethod("smtp:g");
        ewsSession.executeMethod(resolveNamesMethod);
        List<EWSMethod.Item> items = resolveNamesMethod.getResponseItems();
        for (EWSMethod.Item item : items) {
            System.out.println(item);
        }
    }

    public void testGalFind() throws IOException {
        // find a set of contacts
        Map<String, ExchangeSession.Contact> contacts = ewsSession.galFind(ewsSession.startsWith("cn", "a"), null, 100);
        for (ExchangeSession.Contact contact : contacts.values()) {
            System.out.println(contact);
        }
        if (!contacts.isEmpty()) {
            ExchangeSession.Contact testContact = contacts.values().iterator().next();
            contacts = ewsSession.galFind(ewsSession.isEqualTo("cn", testContact.get("cn")), null, 100);
            assertEquals(1, contacts.size());
            contacts = ewsSession.galFind(ewsSession.isEqualTo("email1", testContact.get("email1")), null, 100);
            assertEquals(1, contacts.size());
            contacts = ewsSession.galFind(ewsSession.startsWith("email1", testContact.get("email1")), null, 100);
            assertEquals(1, contacts.size());
            contacts = ewsSession.galFind(ewsSession.and(ewsSession.isEqualTo("cn", testContact.get("cn")),
                    ewsSession.startsWith("email1", testContact.get("email1"))), null, 100);
            assertEquals(1, contacts.size());
        }
    }

    public void testGetUserConfiguration() throws IOException {
        GetUserConfigurationMethod getUserConfigurationMethod = new GetUserConfigurationMethod();
        ewsSession.executeMethod(getUserConfigurationMethod);
        EWSMethod.Item item = getUserConfigurationMethod.getResponseItem();
        assertNotNull(item);
    }

    public void testTimezone() {
        ewsSession.loadVtimezone();
    }

    public void testContactGroup() throws IOException {
        // http://blog.orbitone.com/post/Exchange-webservice-Creating-a-distribution-list
        EWSMethod.Item newItem = new EWSMethod.Item();
        newItem.type = "DistributionList";
        newItem.put("ItemClass", "IPM.DistList");
        newItem.put("Subject", "testlist");
        // force urlcompname on create
        String itemName = UUID.randomUUID().toString() + ".EML";
        List<FieldUpdate> properties = new ArrayList<FieldUpdate>();
        properties.add(Field.createFieldUpdate("urlcompname", itemName));
        //buildFieldUpdates(properties);
        newItem.setFieldUpdates(properties);
        CreateItemMethod createOrUpdateItemMethod = new CreateItemMethod(MessageDisposition.SaveOnly, ewsSession.getFolderId("contacts"), newItem);
        ewsSession.executeMethod(createOrUpdateItemMethod);
        System.out.println(createOrUpdateItemMethod.getStatusCode());
    }

    public void testListContacts() throws IOException {
        List<ExchangeSession.Contact> contacts = ewsSession.searchContacts("contacts", ExchangeSession.CONTACT_ATTRIBUTES, null, 100);
        for (ExchangeSession.Contact contact:contacts) {
            GetItemMethod getItemMethod;
            getItemMethod = new GetItemMethod(BaseShape.ALL_PROPERTIES, ((EwsExchangeSession.Contact)contact).itemId, false);
            ewsSession.executeMethod(getItemMethod);
            System.out.println(getItemMethod.getResponseItems().get(0).getMembers());
            System.out.println(contact.getBody());
        }
    }

    public void testGetUserPhoto() throws IOException {
        String email = ewsSession.getEmail();
        GetUserPhotoMethod userPhotoMethod = new GetUserPhotoMethod(email, GetUserPhotoMethod.SizeRequested.HR240x240);
        ewsSession.executeMethod(userPhotoMethod);
        EWSMethod.Item item = userPhotoMethod.getResponseItem();
        assertNotNull(item);
        assertNotNull(item.mimeContent);
        assertEquals("image/pjpeg", item.type);

    }

    public void testConvertDateFromExchange() throws DavMailException {
        // yyyy-MM-dd'T'HH:mm:ss'Z'
        String value = "2018-11-01T23:40:22Z";
        assertEquals("20181101T234022Z", ewsSession.convertDateFromExchange(value));
    }

    public void testListAllFolders() throws IOException {
        List<ExchangeSession.Folder> folders = ewsSession.getSubFolders("", null, true);
        for (ExchangeSession.Folder folder : folders) {
            System.out.println(folder.folderPath);
        }


    }

    public void testListSharedAllFolders() throws IOException {

        String shared = Settings.getProperty("davmail.shared");

        List<ExchangeSession.Folder> folders = ewsSession.getSubFolders("/users/"+shared+"/", null, true);
        for (ExchangeSession.Folder folder : folders) {
            System.out.println(folder.folderPath);
        }
    }

    public void testListTrashFolders() throws IOException {
        List<ExchangeSession.Folder> folders = ewsSession.getSubFolders("Trash", null, true);
        for (ExchangeSession.Folder folder : folders) {
            System.out.println(folder.folderPath);
        }
    }

    public void testListINBOXFolders() throws IOException {
        List<ExchangeSession.Folder> folders = ewsSession.getSubFolders("INBOX", null, true);
        for (ExchangeSession.Folder folder : folders) {
            System.out.println(folder.folderPath);
        }
    }
}

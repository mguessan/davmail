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

import davmail.Settings;

import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Properties;
import java.util.ResourceBundle;
import java.util.Set;
import java.util.TreeSet;

public class TestExchangeSessionDumpVTimezones extends AbstractExchangeSessionTestCase {
    public void testDumpVtimezones() throws IOException {
        Properties properties = new Properties() {
            @Override
            public synchronized Enumeration<Object> keys() {
                Enumeration keysEnumeration = super.keys();
                TreeSet<String> sortedKeySet = new TreeSet<String>();
                while (keysEnumeration.hasMoreElements()) {
                    sortedKeySet.add((String) keysEnumeration.nextElement());
                }
                final Iterator<String> sortedKeysIterator = sortedKeySet.iterator();
                return new Enumeration<Object>() {

                    public boolean hasMoreElements() {
                        return sortedKeysIterator.hasNext();
                    }

                    public Object nextElement() {
                        return sortedKeysIterator.next();
                    }
                };
            }

        };
        @SuppressWarnings("Since15") Set<String> tzReference = ResourceBundle.getBundle("timezones").keySet();
        Set<String> timezoneids = ResourceBundle.getBundle("timezoneids").keySet();
        Map<String,String> timezoneIndexToIdMap = new HashMap<String,String>();
        for (String timezoneid:timezoneids) {
            timezoneIndexToIdMap.put(ResourceBundle.getBundle("timezoneids").getString(timezoneid), timezoneid);
        }
        Properties tzProperties = new Properties();
        //for (int i = 1; i < 120; i++) {
        for (String tz:tzReference) {
            Settings.setProperty("davmail.timezoneId", tz);
            VObject timezone = session.getVTimezone();
            if (timezone != null && timezone.getProperty("TZID") != null) {
                tzProperties.put(timezone.getPropertyValue("TZID"), timezone.toString());
                String value = timezone.getPropertyValue("TZID").replaceAll("\\\\", "");
                //properties.put(value, String.valueOf(i));
                /*if (timezoneIndexToIdMap.get(String.valueOf(i)) != null) {
                //properties.put(timezoneIndexToIdMap.get(String.valueOf(i)), ResourceBundle.getBundle("timezones").getString(value));
                    System.out.println(timezoneIndexToIdMap.get(String.valueOf(i)).replaceAll(" ", "\\\\ ") + '=' + ResourceBundle.getBundle("timezones").getString(value));
                } else {
                    System.out.println("Missing timezone id: "+i+" "+value);
                }*/
                //noinspection Since15
                if (!ResourceBundle.getBundle("timezones").keySet().contains(value)) {
                    System.out.println("Missing timezone: "+value.replaceAll(" ", "\\\\ "));
                }
            }
            session.vTimezone = null;
        }
        FileOutputStream fileOutputStream = null;
        try {
            fileOutputStream = new FileOutputStream("timezones.properties");
            tzProperties.store(fileOutputStream, "Timezone definitions");
        } finally {
            if (fileOutputStream != null) {
                try {
                    fileOutputStream.close();
                } catch (IOException e) {
                    // ignore
                }
            }
        }
    }

}

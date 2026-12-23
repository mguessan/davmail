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

package davmail.http;

import javax.net.ssl.X509TrustManager;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

/**
 * Trust all certificates
 */
public final class TrustAllManager implements X509TrustManager {

    private static final boolean DENIED = false;
    private static final X509Certificate[] ACCEPTED_ISSUERS = new X509Certificate[0];

    /**
     * Trust all clients
     *
     * @param x509Certificates the certificates
     * @param authType         auth type
     */
    @Override
    public void checkClientTrusted(final X509Certificate[] x509Certificates, final String authType) throws CertificateException {
        // Trust any client
        if (DENIED) {
            throw new CertificateException("Access denied");
        }
    }

    /**
     * Trust all servers
     *
     * @param x509Certificates the certificates
     * @param authType         auth type
     */
    @Override
    public void checkServerTrusted(final X509Certificate[] x509Certificates, final String authType) throws CertificateException {
        // Trust any server
        if (DENIED) {
            throw new CertificateException("Access denied");
        }
    }

    /**
     * Accept no issuers
     *
     * @return null (no issuer)
     */
    @Override
    public X509Certificate[] getAcceptedIssuers() {
        // Accept none
        return ACCEPTED_ISSUERS;
    }

}



import javax.net.SocketFactory;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.InputStream;
import java.net.Authenticator;
import java.net.InetAddress;
import java.net.PasswordAuthentication;
import java.net.Socket;
import java.net.URL;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

public class RunHttpSpnego {

    static final String kuser = "testuser"; // your account name
    static final String kpass = "P@ssw1rd"; // your password for the account
    static final String ewsUrl = "https://companyexch01.company.local:443/EWS/Exchange.asmx";

    static class TrustAllManager implements X509TrustManager {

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


    static class TrustAllSocketFactory extends SSLSocketFactory {

        public static SocketFactory getDefault() {
            TrustManager[] trustAllCerts = new TrustManager[]{
                    new TrustAllManager()
            };

            try {
                SSLContext sc = SSLContext.getInstance("TLS");
                sc.init(null, trustAllCerts, new java.security.SecureRandom());
                return sc.getSocketFactory();
            } catch (NoSuchAlgorithmException | KeyManagementException e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public String[] getDefaultCipherSuites() {
            throw new UnsupportedOperationException();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            throw new UnsupportedOperationException();
        }

        @Override
        public Socket createSocket(Socket socket, String host, int port, boolean autoClose) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Socket createSocket(String host, int port) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress clientHost, int clientPort) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Socket createSocket(InetAddress host, int port) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Socket createSocket(InetAddress host, int port, InetAddress clientHost, int clientPort) {
            throw new UnsupportedOperationException();
        }
    }

    static class MyAuthenticator extends Authenticator {
        public PasswordAuthentication getPasswordAuthentication() {
            // I haven't checked getRequestingScheme() here, since for NTLM
            // and Negotiate, the usrname and password are all the same.
            System.err.println("Feeding username and password for "
                    + getRequestingScheme());
            return (new PasswordAuthentication(kuser, kpass.toCharArray()));
        }
    }

    public static void main(String[] args) throws Exception {
        //System.setProperty("java.security.krb5.conf", "krb5.conf");
        //System.setProperty("java.security.auth.login.config", "login.conf");

        Authenticator.setDefault(new MyAuthenticator());
        URL url = new URL(ewsUrl);
        HttpsURLConnection httpsCon = (HttpsURLConnection) url.openConnection();
        httpsCon.setHostnameVerifier(new HostnameVerifier()
        {
            public boolean verify(String hostname, SSLSession session)
            {
                return true;
            }
        });
        httpsCon.setSSLSocketFactory((SSLSocketFactory) TrustAllSocketFactory.getDefault());
        httpsCon.connect();
        InputStream is = httpsCon.getInputStream();
        int nread = 0;
        byte [] buf = new byte[8192];
        while ((nread = is.read(buf)) != -1)
        {
            //System.out.write(buf, 0, nread);
        }
        System.out.println(httpsCon.getResponseCode());
    }
}

import davmail.Settings;
import davmail.exchange.auth.KerberosCheck;
import davmail.http.DavGatewaySSLSocketFactory;
import davmail.http.DavMailSPNegoSchemeFactory;
import org.apache.http.HttpEntity;
import org.apache.http.HttpResponse;
import org.apache.http.auth.AuthSchemeProvider;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.Credentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.client.HttpClient;
import org.apache.http.client.config.AuthSchemes;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpUriRequest;
import org.apache.http.config.Registry;
import org.apache.http.config.RegistryBuilder;
import org.apache.http.conn.socket.ConnectionSocketFactory;
import org.apache.http.conn.socket.PlainConnectionSocketFactory;
import org.apache.http.conn.ssl.SSLConnectionSocketFactory;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClients;
import org.apache.http.impl.conn.BasicHttpClientConnectionManager;
import org.apache.http.util.EntityUtils;

import javax.net.SocketFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.security.KeyManagementException;
import java.security.NoSuchAlgorithmException;
import java.security.Principal;
import java.security.Security;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

public class KerberosAuthExample {


    public static void callServer(String url) throws IOException {
        HttpClient httpclient = getHttpClient();

        try {

            HttpUriRequest request = new HttpGet(url);
            HttpResponse response = httpclient.execute(request);
            HttpEntity entity = response.getEntity();

            System.out.println("----------------------------------------");

            System.out.println("STATUS >> " + response.getStatusLine());

            if (entity != null) {
                System.out.println("RESULT >> " + EntityUtils.toString(entity));
            }

            System.out.println("----------------------------------------");

            EntityUtils.consume(entity);

        } finally {
            httpclient.getConnectionManager().shutdown();
        }

    }

    private static CloseableHttpClient getHttpClient() {

        Credentials use_jaas_creds = new Credentials() {
            public String getPassword() {
                return null;
            }

            public Principal getUserPrincipal() {
                return null;
            }
        };

        RegistryBuilder<ConnectionSocketFactory> schemeRegistry = RegistryBuilder.create();
        schemeRegistry.register("http", new PlainConnectionSocketFactory());
        schemeRegistry.register("https", new SSLConnectionSocketFactory(new DavGatewaySSLSocketFactory(),
                new String[]{"TLSv1", "TLSv1.1", "TLSv1.2", "TLSv1.3"}, null,
                SSLConnectionSocketFactory.getDefaultHostnameVerifier()));



        CredentialsProvider credsProvider = new BasicCredentialsProvider();
        credsProvider.setCredentials(new AuthScope(null, -1, null), use_jaas_creds);
        Registry<AuthSchemeProvider> authSchemeRegistry = RegistryBuilder.<AuthSchemeProvider>create().register(AuthSchemes.SPNEGO, new DavMailSPNegoSchemeFactory()).build();
        CloseableHttpClient httpclient = HttpClients.custom()
                .setDefaultAuthSchemeRegistry(authSchemeRegistry)
                .setConnectionManager(new BasicHttpClientConnectionManager(schemeRegistry.build()))
                .setDefaultCredentialsProvider(credsProvider).build();

        return httpclient;
    }

    public static void main(String[] args) throws IOException {
        Settings.setProperty("davmail.url", "https://COMPANYEXCH01.company.local/EWS/Exchange.asmx");
        KerberosCheck kerberosCheck = new KerberosCheck();
        if (kerberosCheck.checkKerberosAuthentication()) {
            System.out.println("Kerberos authentication successful");
        } else {
            System.out.println("Kerberos authentication failed");
        }

        //System.setProperty("java.security.krb5.conf", "krb5.conf");
        //System.setProperty("java.security.auth.login.config", "login.conf");
        //System.setProperty("javax.security.auth.useSubjectCredsOnly", "false");

        Security.setProperty("login.configuration.provider", "davmail.http.KerberosLoginConfiguration");

        // System.setProperty("sun.security.krb5.debug", "true");
        // System.setProperty("sun.security.jgss.debug", "true");

        // Setting default callback handler to avoid prompting for password on command line
        // check https://github.com/frohoff/jdk8u-dev-jdk/blob/master/src/share/classes/sun/security/jgss/GSSUtil.java#L241
        //Security.setProperty("auth.login.defaultCallbackHandler", "net.curiousprogrammer.auth.kerberos.example.KerberosCallBackHandler");

        callServer("https://companyexch01.company.local/EWS/Exchange.asmx");
    }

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
                    new RunHttpSpnego.TrustAllManager()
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

}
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

import davmail.AbstractDavMailTestCase;
import davmail.Settings;
import org.apache.commons.codec.binary.Base64;
import org.apache.http.HttpException;
import org.apache.http.HttpResponseInterceptor;
import org.apache.http.auth.AuthSchemeProvider;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.NTCredentials;
import org.apache.http.client.CredentialsProvider;
import org.apache.http.client.config.AuthSchemes;
import org.apache.http.client.config.CookieSpecs;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.config.Registry;
import org.apache.http.config.RegistryBuilder;
import org.apache.http.conn.HttpRoutedConnection;
import org.apache.http.conn.ManagedHttpClientConnection;
import org.apache.http.conn.socket.ConnectionSocketFactory;
import org.apache.http.conn.socket.PlainConnectionSocketFactory;
import org.apache.http.conn.ssl.NoopHostnameVerifier;
import org.apache.http.conn.ssl.SSLConnectionSocketFactory;
import org.apache.http.impl.auth.BasicSchemeFactory;
import org.apache.http.impl.auth.DigestSchemeFactory;
import org.apache.http.impl.auth.NTLMSchemeFactory;
import org.apache.http.impl.auth.SPNegoSchemeFactory;
import org.apache.http.impl.client.*;
import org.apache.http.impl.conn.BasicHttpClientConnectionManager;
import org.apache.http.impl.conn.DefaultManagedHttpClientConnection;
import org.apache.http.protocol.ExecutionContext;
import org.apache.http.protocol.HttpContext;
import org.apache.log4j.Level;

import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UnsupportedEncodingException;
import java.lang.reflect.Field;
import java.net.*;
//import java.net.http.HttpClient;
//import java.net.http.HttpRequest;
//import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Security;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;

public class TestNTLMRequest extends AbstractDavMailTestCase {
    static {
        Security.setProperty("ssl.SocketFactory.provider", "davmail.http.DavGatewaySSLSocketFactory");
        HttpClientAdapter httpClientAdapter = new HttpClientAdapter("http://localhost");
    }

    static boolean trustAllCertificates = true;

    protected static Registry<ConnectionSocketFactory> buildSchemeRegistry() {
        SSLSocketFactory sslSocketFactory;
        HostnameVerifier hostnameVerifier;
        if (trustAllCertificates) {
            sslSocketFactory = (SSLSocketFactory) TrustAllSocketFactory.getDefault();
            hostnameVerifier = new NoopHostnameVerifier();
        } else {
            sslSocketFactory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            hostnameVerifier = SSLConnectionSocketFactory.getDefaultHostnameVerifier();
        }

        RegistryBuilder<ConnectionSocketFactory> schemeRegistry = RegistryBuilder.create();
        schemeRegistry.register("http", new PlainConnectionSocketFactory());
        schemeRegistry.register("https", new SSLConnectionSocketFactory(sslSocketFactory,
                new String[]{"TLSv1.2"}, null,
                hostnameVerifier));
        return schemeRegistry.build();
    }

    private Registry<AuthSchemeProvider> getAuthSchemeRegistry() {
        final RegistryBuilder<AuthSchemeProvider> registryBuilder = RegistryBuilder.create();
        registryBuilder
                .register(AuthSchemes.NTLM, new DavMailNTLMSchemeFactory())
                .register(AuthSchemes.BASIC, new BasicSchemeFactory())
                .register(AuthSchemes.DIGEST, new DigestSchemeFactory());
        if (Settings.getBooleanProperty("davmail.enableKerberos")) {
            registryBuilder.register(AuthSchemes.SPNEGO, new DavMailSPNegoSchemeFactory());
        }

        return registryBuilder.build();
    }

    private RequestConfig getRequestConfig() {
        HashSet<String> authSchemes = new HashSet<>();
        if (Settings.getBooleanProperty("davmail.enableKerberos")) {
            authSchemes.add(AuthSchemes.SPNEGO);
            authSchemes.add(AuthSchemes.KERBEROS);
        } else {
            authSchemes.add(AuthSchemes.NTLM);
            authSchemes.add(AuthSchemes.BASIC);
            authSchemes.add(AuthSchemes.DIGEST);
        }
        return RequestConfig.custom()
                // socket connect timeout
                .setConnectTimeout(Settings.getIntProperty("davmail.exchange.connectionTimeout", 10) * 1000)
                // inactivity timeout
                .setSocketTimeout(Settings.getIntProperty("davmail.exchange.soTimeout", 120) * 1000)
                .setTargetPreferredAuthSchemes(authSchemes)
                .build();
    }


    public void testBasicGetRequest() throws IOException, ClassNotFoundException, NoSuchFieldException, IllegalAccessException {
        Settings.getLoggingLevel("httpclient.wire");
        Settings.setLoggingLevel("org.apache.http", Level.DEBUG);
        Settings.setLoggingLevel("org.apache.http.wire", Level.DEBUG);
        Settings.setLoggingLevel("org.apache.http.conn.ssl", Level.DEBUG);


        Settings.setProperty("davmail.server", "false");

        String WORKSTATION_NAME = "UNKNOWN";
        String userid = "mickael.guessant@labiam.local";
        //String domain = "lab";
        String password = "oW7KS8?K8PY=\"";

        CredentialsProvider credentialsProvider = new BasicCredentialsProvider();
        NTCredentials credentials = new NTCredentials(userid, password, WORKSTATION_NAME, "");
        credentialsProvider.setCredentials(AuthScope.ANY, credentials);

        HttpClientBuilder clientBuilder = HttpClientBuilder.create()
                .disableRedirectHandling()
                .setDefaultRequestConfig(RequestConfig.custom()
                        // socket connect timeout
                        .setConnectTimeout(60 * 1000)
                        // inactivity timeout
                        .setSocketTimeout(60 * 1000)
                        .setCookieSpec(CookieSpecs.STANDARD)
                        .build())
                .setDefaultAuthSchemeRegistry(getAuthSchemeRegistry())
                .setDefaultCredentialsProvider(credentialsProvider)
                .setConnectionManager(new BasicHttpClientConnectionManager(buildSchemeRegistry()))
                .setConnectionManagerShared(true)
                /*.addInterceptorFirst((HttpResponseInterceptor) (httpResponse, httpContext) -> {
                    ManagedHttpClientConnection routedConnection= (ManagedHttpClientConnection)httpContext.getAttribute(ExecutionContext.HTTP_CONNECTION);
                        Certificate[] certificates= routedConnection.getSSLSession().getPeerCertificates();
                        // Assume that PEER_CERTIFICATES is a constant you've defined
                        httpContext.setAttribute("PEER_CERTIFICATES", certificates);
                })*/;

        RegistryBuilder<ConnectionSocketFactory> schemeRegistry = RegistryBuilder.create();
        schemeRegistry.register("http", new PlainConnectionSocketFactory());
        schemeRegistry.register("https", new SSLConnectionSocketFactory(new DavGatewaySSLSocketFactory(),
                new String[]{"TLSv1", "TLSv1.1", "TLSv1.2"}, null,
                SSLConnectionSocketFactory.getDefaultHostnameVerifier()));

        clientBuilder = HttpClientBuilder.create()
                .disableRedirectHandling()
                .setDefaultRequestConfig(getRequestConfig())
                .setUserAgent(Settings.getUserAgent())
                .setDefaultAuthSchemeRegistry(getAuthSchemeRegistry())
                // httpClient is not shared between clients, do not track connection state
                .disableConnectionState()
                .setDefaultCredentialsProvider(credentialsProvider)
                .setConnectionManager(new BasicHttpClientConnectionManager(schemeRegistry.build()));

        //Settings.setProperty("davmail.defaultDomain", );
        HttpClientAdapter httpClientAdapter = new HttpClientAdapter("https://labiam-cyberark.LABIAM.local/test/");
        httpClientAdapter.setCredentials(username, password);
        //httpClientAdapter.buildHttpClientBuilder(username, password);
//httpClientAdapter.buildHttpClient(username, password)
        try (CloseableHttpClient httpClient = clientBuilder.build()/*clientBuilder.build()*/) {
            HttpGet httpget = new HttpGet("https://labiam-cyberark.LABIAM.local/test/");
            try (CloseableHttpResponse response = httpClient.execute(httpget)) {
                Class<?> httpResponseProxyClass = Class.forName("org.apache.http.impl.execchain.HttpResponseProxy");
                Field connHolderField = httpResponseProxyClass.getDeclaredField("connHolder");
                connHolderField.setAccessible(true);
                Object connHolder = connHolderField.get(response);

                /*Class<?> connectionHolderClass = Class.forName("org.apache.http.impl.execchain.ConnectionHolder");
                Field managedConnField = connectionHolderClass.getDeclaredField("managedConn");
                managedConnField.setAccessible(true);
                Object managedConn = managedConnField.get(connHolder);

                Socket sslSocket = ((DefaultManagedHttpClientConnection) managedConn).getSocket();
                Class<?> sslSocketImplClass = sslSocket.getClass();
                Class<?> transportContextClass = Class.forName("sun.security.ssl.TransportContext");

                Field tlsTransportContextField = sslSocketImplClass.getDeclaredField("conContext");
                Field clientVerifyDataField = transportContextClass.getDeclaredField("clientVerifyData");

                clientVerifyDataField.setAccessible(true);
                tlsTransportContextField.setAccessible(true);

                Object sslSocketTransportContext = tlsTransportContextField.get(sslSocket);
                byte[] clientVerifyData = (byte[]) clientVerifyDataField.get(sslSocketTransportContext);

                byte[] prefix = "tls-unique:".getBytes();
                byte[] channelBindingInfo = Arrays.copyOf(prefix, prefix.length + clientVerifyData.length);
                System.arraycopy(clientVerifyData, 0, channelBindingInfo, prefix.length, clientVerifyData.length);
                */
                // --add-exports java.base/sun.security.ssl=ALL-UNNAMED


                //System.out.println(channelBindingInfo);
                //System.out.println(new String(channelBindingInfo));

                //SSLSocketImpl sslSocket = (SSLSocketImpl) ((LoggingManagedHttpClientConnection) ((HttpResponseProxy) response).connHolder.managedConn).getSocket();

                //sslSocket.conContext.clientVerifyData;

                String responseString = new BasicResponseHandler().handleResponse(response);
                System.out.println(responseString);
            }
        }
    }
/*
    public void testNTLMFlags() {
        int type3Flags = NtlmFlags.NTLMSSP_NEGOTIATE_NTLM2 | NtlmFlags.NTLMSSP_NEGOTIATE_ALWAYS_SIGN |
                NtlmFlags.NTLMSSP_NEGOTIATE_NTLM | NtlmFlags.NTLMSSP_NEGOTIATE_UNICODE;
        System.out.println(" flags: 0x" + Integer.toHexString(type3Flags));


        long recotype3Flags = 2726920709l & (0xffffffff ^ (NtlmFlags.NTLMSSP_TARGET_TYPE_DOMAIN | NtlmFlags.NTLMSSP_TARGET_TYPE_SERVER));
        System.out.println(" flags: 0x" + Long.toHexString(recotype3Flags));

        Type3Message type3Message = new Type3Message();
        type3Message.setFlags(Integer.decode("0x5d777dfb"));
        System.out.println(type3Message);
        // firefox NTLM Flags: 0x-5d777dfb ["Negotiate Unicode", "Request Target", "Negotiate NTLM", "Negotiate Always Sign", "Negotiate NTLM2 Key", "Negotiate Target Info", "unknown", "Negotiate 128", "Negotiate 56"]

        int ffType3Flags = NtlmFlags.NTLMSSP_NEGOTIATE_UNICODE |
                NtlmFlags.NTLMSSP_REQUEST_TARGET |
                NtlmFlags.NTLMSSP_NEGOTIATE_NTLM |
                NtlmFlags.NTLMSSP_NEGOTIATE_ALWAYS_SIGN |
                NtlmFlags.NTLMSSP_NEGOTIATE_NTLM2 |
                NtlmFlags.NTLMSSP_NEGOTIATE_TARGET_INFO |
                NtlmFlags.NTLMSSP_NEGOTIATE_128 |
                NtlmFlags.NTLMSSP_NEGOTIATE_56;

        System.out.println(" flags: 0x" + Integer.toHexString(ffType3Flags));

    }
*/
    /*
    public void testNTLMMessages() throws IOException, InvalidKeyException, NoSuchAlgorithmException {
        String WORKSTATION_NAME = "UNKNOWN";
        String userid = "mickael.guessant";
        String domain = "lab";
        String password = "S3cr3tP@ssw0rd";

        final byte[] passwordHash = NTLMAuthentication.md4(password.getBytes(StandardCharsets.UTF_16LE));

        NTLMAuthentication.channelBindingInfo = "test".getBytes(StandardCharsets.UTF_8);

        NTLMAuthentication ntlmAuthentication = new NTLMAuthentication(domain, userid, passwordHash, WORKSTATION_NAME);
        ntlmAuthentication.context.targetInfo = "test".getBytes(StandardCharsets.UTF_8);
        ntlmAuthentication.context.timestamp = "00000000".getBytes(StandardCharsets.UTF_8);

        // parse type 2 message
        byte[] challenge = new Base64().decode("TlRMTVNTUAACAAAADAAMADgAAAAVgoniBIr7XHOKxaIAAAAAAAAAALYAtgBEAAAACgBjRQAAAA9MAEEAQgBJAEEATQACAAwATABBAEIASQBBAE0AAQAeAEwAQQBCAEkAQQBNAC0AQwBZAEIARQBSAEEAUgBLAAQAGABMAEEAQgBJAEEATQAuAGwAbwBjAGEAbAADADgAbABhAGIAaQBhAG0ALQBjAHkAYgBlAHIAYQByAGsALgBMAEEAQgBJAEEATQAuAGwAbwBjAGEAbAAFABgATABBAEIASQBBAE0ALgBsAG8AYwBhAGwABwAIAH1AT8xzp9oBAAAAAA==");
        ntlmAuthentication.parseNtlmChallenge(challenge);
        byte[] msg3 = ntlmAuthentication.generateNtlmAuthenticate();
        System.out.println(new Base64().encodeAsString(msg3));


        System.out.println(msg3.length);

        int domainNameLen = ntlmAuthentication.context.domainUbytes.length;
        int userNameLen = ntlmAuthentication.context.userNameUbytes.length;

        byte[] workstationBytes = NTLMAuthentication.unicode(ntlmAuthentication.context.workstation);
        int workstationLen = workstationBytes.length;
        byte[] msg = null;

        byte[] ntChallengeResp = ntlmAuthentication.getNtChallengeResp();
        int ntChallengeLen = ntChallengeResp.length;

        int NTLM_AUTHENTICATE_PAYLOAD_OFFSET = 88;

        ByteBuffer token = ByteBuffer.allocate(NTLM_AUTHENTICATE_PAYLOAD_OFFSET +
                NTLMAuthentication.NTLM_LMCHALLENAGERESPONSE.length
                + ntChallengeLen + domainNameLen + userNameLen + workstationLen).order(ByteOrder.LITTLE_ENDIAN);
        // set NTLM signature and message type
        token.put(NTLMAuthentication.NTLM_HEADER_SIGNATURE, 0, NTLMAuthentication.NTLM_HEADER_SIGNATURE.length);
        token.putInt(NTLMAuthentication.NTLM_MESSAGE_TYPE_AUTHENTICATE); // type 3

        // start of payload data
        int offset = NTLM_AUTHENTICATE_PAYLOAD_OFFSET;
        // LM challenge response
        token.putShort((short) 0);
        token.putShort((short) 0);
        token.putInt(offset);
        offset += NTLMAuthentication.NTLM_LMCHALLENAGERESPONSE.length;
        // NT challenge response
        token.putShort((short) ntChallengeLen);
        token.putShort((short) ntChallengeLen);
        token.putInt(offset);
        offset += ntChallengeLen;

        // domain name fields
        token.putShort((short) domainNameLen);
        token.putShort((short) domainNameLen);
        token.putInt(offset);
        offset += domainNameLen;

        // user name fields
        token.putShort((short) userNameLen);
        token.putShort((short) userNameLen);
        token.putInt(offset);
        offset += userNameLen;

        // workstation fields
        token.putShort((short) workstationLen);
        token.putShort((short) workstationLen);
        token.putInt(offset);
        offset += workstationLen;

        // not used = encrypted random session key fields
        token.putShort((short) 0);
        token.putShort((short) 0);
        token.putInt(offset);

        // same negotiate flags sent in negotiate message
        token.putInt((int) ntlmAuthentication.context.negotiateFlags);

        // version - not used but need to send blank to separate from MIC otherwise server confuses this with MIC
        token.put(NTLMAuthentication.NTLMSSP_VERSION, 0, NTLMAuthentication.NTLMSSP_VERSION.length);

        // 0 the MIC field first for calculation
        byte[] mic = new byte[NTLMAuthentication.NTLM_MIC_LENGTH];
        int micPosition = token.position(); // save position
        token.put(mic, 0, NTLMAuthentication.NTLM_MIC_LENGTH);

        // payload data
        token.put(NTLMAuthentication.NTLM_LMCHALLENAGERESPONSE, 0, NTLMAuthentication.NTLM_LMCHALLENAGERESPONSE.length);
        token.put(ntChallengeResp, 0, ntChallengeLen);
        token.put(ntlmAuthentication.context.domainUbytes, 0, domainNameLen);
        token.put(ntlmAuthentication.context.userNameUbytes, 0, userNameLen);
        token.put(workstationBytes, 0, workstationLen);

        msg = token.array();

        //Client Receives a CHALLENGE_MESSAGE from the Server
        //MIC is calculated by using a 0 MIC then hmacMD5 of session key and concat of the 3 msgs

        if (null != ntlmAuthentication.context.timestamp && 0 < ntlmAuthentication.context.timestamp.length) {
            SecretKeySpec keySpec = new SecretKeySpec(ntlmAuthentication.context.sessionBaseKey, "HmacMD5");
            ntlmAuthentication.context.mac.init(keySpec);
            ntlmAuthentication.context.mac.update(ntlmAuthentication.context.negotiateMsg);
            ntlmAuthentication.context.mac.update(ntlmAuthentication.context.challengeMsg);
            mic = ntlmAuthentication.context.mac.doFinal(msg);

            // put calculated MIC into Authenticate msg
            System.arraycopy(mic, 0, msg, micPosition, NTLMAuthentication.NTLM_MIC_LENGTH);
        }

        System.out.println(new Base64().encodeAsString(msg3));

    }
*/
    public static int getShort(byte[] data, int offset) {
        return (data[offset] & 0xFF) + ((data[offset + 1] & 0xFF) << 8);
    }

    public static int getInt(byte[] data, int offset) {
        return (data[offset] & 0xFF) + ((data[offset + 1] & 0xFF) << 8) + ((data[offset + 2] & 0xFF) << 16) + ((data[offset + 3] & 0xFF) << 24);
    }

    public static String getStringValue(byte[] data, int offset, String encoding) throws UnsupportedEncodingException {
        int length = getShort(data, offset);
        int maxLength = getShort(data, offset + 2);
        int valueOffset = getInt(data, offset + 4);
        String value = "";
        if (valueOffset + length <= data.length) {
            value = new String(data, valueOffset, length, encoding);
        }
        return "(length: " + length + " maxLength: " + maxLength + " offset: " + valueOffset + " value:" + value + ")";
    }

    public static String getValueType(int valueType) {
        if (valueType == 1) {
            return "WINS";
        } else if (valueType == 2) {
            return "NT Domain";
        } else if (valueType == 3) {
            return "DNS";
        } else if (valueType == 4) {
            return "W2K Domain";
        } else {
            return String.valueOf(valueType);
        }
    }

    public static String getValues(byte[] data, int offset, String encoding) throws UnsupportedEncodingException {
        StringBuilder buffer = new StringBuilder();
        int length = getShort(data, offset);
        int maxLength = getShort(data, offset + 2);
        int valueOffset = getInt(data, offset + 4);
        // String array available at valueOffset
        int valueType = getShort(data, valueOffset);
        int valueLength = getShort(data, valueOffset + 2);
        while (valueLength > 0) {
            String value = new String(data, valueOffset + 4, valueLength, encoding);
            buffer.append("(").append(getValueType(valueType)).append(": ").append(value).append(")");
            valueOffset += valueLength + 4;
            valueType = getShort(data, valueOffset);
            valueLength = getShort(data, valueOffset + 2);
        }

        return buffer.toString();
    }

    public static String toHexString(byte[] data) {
        StringBuilder buffer = new StringBuilder();
        for (byte b : data) {
            if ((b & 0xF0) == 0) {
                buffer.append('0');
            }
            buffer.append(Integer.toHexString(b & 0xFF));
        }
        return buffer.toString();
    }


    public static String getByteValue(byte[] data, int offset) throws UnsupportedEncodingException {
        int length = getShort(data, offset);
        int maxLength = getShort(data, offset + 2);
        int valueOffset = getInt(data, offset + 4);
        byte[] value = getBytes(data, valueOffset, length);
        return "(length: " + length + " maxLength: " + maxLength + " offset: " + valueOffset + " value:" + toHexString(value) + ")";
    }

    public static byte[] getBytes(byte[] data, int offset, int length) throws UnsupportedEncodingException {
        byte[] value = null;
        if (offset + length <= data.length) {
            value = new byte[length];
            System.arraycopy(data, offset, value, 0, length);
        }
        return value;
    }

    public void testCbt() throws IOException, URISyntaxException, InterruptedException {
        System.setProperty("java.util.logging.config.file", "logging.properties");

        String WORKSTATION_NAME = "UNKNOWN";
        final String userid = "mickael.guessant@labiam.local";
        String domain = "lab";
        final String password = "test";

        Authenticator.setDefault(new Authenticator() {
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(userid, password.toCharArray());
            }
        });

        System.setProperty("jdk.https.negotiate.cbt", "always");
        String urlString = "https://labiam-cyberark.LABIAM.local/test/";
        URL url = URI.create(urlString).toURL();
        HttpsURLConnection httpsURLConnection = (HttpsURLConnection) url.openConnection();
        BufferedReader in = new BufferedReader(new InputStreamReader(httpsURLConnection.getInputStream()));

        String line;

        while ((line = in.readLine()) != null) {
            System.out.println(line);
        }

        /*java.net.http.HttpClient client = java.net.http.HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_2)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(60))
                //.proxy(ProxySelector.of(new InetSocketAddress("proxy.example.com", 80)))
                .authenticator(new Authenticator() {
                    protected PasswordAuthentication getPasswordAuthentication() {
                        return new PasswordAuthentication(userid, password.toCharArray());
                    }
                })
                .build();
        HttpRequest httpRequest = HttpRequest.newBuilder(new URI(urlString)).build();
        HttpResponse<String> response = client.send(httpRequest, HttpResponse.BodyHandlers.ofString());
        System.out.println(response.statusCode());
        System.out.println(response.body());*/
    }

    public static byte[] createCbData(X509Certificate serverCertificate) throws NoSuchAlgorithmException, CertificateEncodingException {
        final byte[] prefix = "tls-server-end-point:".getBytes();
        String hashAlg = serverCertificate.getSigAlgName().toUpperCase(Locale.ENGLISH).replace("SHA", "SHA-");
        int ind = hashAlg.indexOf("WITH");
        if (ind > 0) {
            hashAlg = hashAlg.substring(0, ind);
            if (hashAlg.equals("MD5") || hashAlg.equals("SHA-1")) {
                hashAlg = "SHA-256";
            }
        } else {
            hashAlg = "SHA-256";
        }
        MessageDigest md = MessageDigest.getInstance(hashAlg);
        byte[] hash = md.digest(serverCertificate.getEncoded());
        byte[] cbData = Arrays.copyOf(prefix, prefix.length + hash.length);
        System.arraycopy(hash, 0, cbData, prefix.length, hash.length);
        return cbData;
    }

}

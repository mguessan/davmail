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

package davmail.exchange.auth;

import davmail.BundleMessage;
import davmail.util.IOUtil;
import org.codehaus.jettison.json.JSONException;
import org.codehaus.jettison.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * Runs the optional WebKitGTK sign-in window and handles its private process connection.
 * AD FS pages can restrict connections to their own origin, blocking SWT's BrowserFunction
 * bridge on Linux. WebKitGTK accepts separate arguments in an isolated script world, so
 * credentials can stay out of evaluated script text and SWT timeout diagnostics.
 */
final class AdfsOAuthBrowserGtk {
    private AdfsOAuthBrowserGtk() {
    }

    static String authenticate(AdfsOAuthBrowser signIn) throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw signIn.fail("AD FS sign-in was interrupted.");
        }
        Process helper;
        try (InputStream script = AdfsOAuthBrowserGtk.class.getResourceAsStream("adfs-oauth-browser.py")) {
            if (script == null) {
                signIn.browserUnavailable();
                return null;
            }
            String source = new String(IOUtil.readFully(script), StandardCharsets.UTF_8);
            // Only packaged source is passed on the command line. Protocol data travels over pipes.
            helper = new ProcessBuilder("/usr/bin/python3", "-I", "-c", source)
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .start();
        } catch (IOException | SecurityException e) {
            signIn.browserUnavailable();
            return null;
        }

        Thread connection = new Thread(() -> connect(signIn, helper), "DavMail AD FS browser");
        connection.setDaemon(true);
        try {
            connection.start();
            return signIn.awaitCode();
        } finally {
            // The connection closes the pipe after a terminal event. A stalled helper can
            // block a pipe write, so wait for the process without trying to close that pipe here.
            try {
                if (!helper.waitFor(1, TimeUnit.SECONDS)) {
                    helper.destroyForcibly();
                }
            } catch (InterruptedException e) {
                helper.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void connect(AdfsOAuthBrowser signIn, Process helper) {
        boolean ready = false;
        try (BufferedReader messages = new BufferedReader(new InputStreamReader(helper.getInputStream(), StandardCharsets.UTF_8));
             BufferedWriter replies = new BufferedWriter(new OutputStreamWriter(helper.getOutputStream(), StandardCharsets.UTF_8))) {
            String line;
            while (!signIn.isFinished() && (line = messages.readLine()) != null) {
                JSONObject message = new JSONObject(line);
                String event = message.getString("event");
                JSONObject reply;
                if (!ready) {
                    if (!"ready".equals(event)) {
                        break;
                    }
                    ready = true;
                    reply = new JSONObject()
                            .put("url", signIn.getAuthorizeUri().toASCIIString())
                            .put("origin", signIn.getOrigin())
                            .put("formActionPolicy", signIn.getFormActionPolicy())
                            .put("title", BundleMessage.format("UI_DAVMAIL_GATEWAY"));
                } else {
                    reply = handleEvent(signIn, message, event);
                }
                if (!signIn.isFinished()) {
                    replies.write(reply.toString());
                    replies.newLine();
                    replies.flush();
                }
            }
        } catch (IOException | JSONException | RuntimeException e) {
            // Transport/library exceptions can include a URL or protocol data.
        } finally {
            if (!signIn.isFinished()) {
                if (ready) {
                    signIn.fail("The AD FS sign-in browser disconnected.");
                } else {
                    signIn.browserUnavailable();
                }
            }
        }
    }

    private static JSONObject handleEvent(AdfsOAuthBrowser signIn, JSONObject message, String event) throws JSONException {
        JSONObject reply = new JSONObject();
        switch (event) {
            case "navigation":
                return reply.put("allow", signIn.allowNavigation(message.getString("location")));
            case "committed":
                signIn.documentCommitted(message.getString("location"));
                break;
            case "loaded":
                return reply.put("inspect", signIn.canInspectPage(message.getString("location")));
            case "passwordForm":
                String[] credentials = signIn.inspectPasswordForm(message.getString("location"), message.getString("status"));
                if (credentials != null) {
                    reply.put("userid", credentials[0]).put("password", credentials[1]);
                }
                break;
            case "submitted":
                signIn.passwordSubmissionFinished(message.getString("status"));
                break;
            case "closed":
                signIn.fail("The AD FS sign-in window was closed.");
                break;
            case "tlsError":
                signIn.fail("The AD FS sign-in browser could not verify the server's TLS certificate.");
                break;
            case "loadError":
                signIn.fail("DavMail could not load the AD FS sign-in page.");
                break;
            default:
                signIn.fail("The AD FS sign-in browser returned an invalid response.");
                break;
        }
        return reply;
    }
}

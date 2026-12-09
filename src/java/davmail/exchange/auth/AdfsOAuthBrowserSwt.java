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
import davmail.ui.tray.SwtGatewayTray;
import org.eclipse.swt.SWT;
import org.eclipse.swt.SWTError;
import org.eclipse.swt.browser.Browser;
import org.eclipse.swt.browser.BrowserFunction;
import org.eclipse.swt.browser.LocationAdapter;
import org.eclipse.swt.browser.LocationEvent;
import org.eclipse.swt.browser.ProgressAdapter;
import org.eclipse.swt.browser.ProgressEvent;
import org.eclipse.swt.graphics.Image;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;

import java.io.IOException;

/** SWT implementation of the direct AD FS browser sign-in. */
final class AdfsOAuthBrowserSwt {
    private final AdfsOAuthBrowser signIn;
    private final Display display;
    private Shell shell;

    private AdfsOAuthBrowserSwt(AdfsOAuthBrowser signIn, Display display) {
        this.signIn = signIn;
        this.display = display;
    }

    static String authenticate(AdfsOAuthBrowser signIn) throws IOException {
        if (Boolean.getBoolean("org.eclipse.swt.internal.webkitgtk.ignoretlserrors")) {
            signIn.browserUnavailable();
            return null;
        }
        Display display;
        try {
            SwtGatewayTray.initDisplay();
            if (Thread.currentThread().isInterrupted()) {
                throw signIn.fail("AD FS sign-in was interrupted.");
            }
            display = Display.getDefault();
        } catch (RuntimeException | LinkageError | SWTError e) {
            return null;
        } catch (Error e) {
            // SwtGatewayTray wraps display startup failures in an Error.
            if (e.getClass() == Error.class) {
                return null;
            }
            throw e;
        }

        AdfsOAuthBrowserSwt window = new AdfsOAuthBrowserSwt(signIn, display);
        try {
            display.asyncExec(window::open);
        } catch (RuntimeException e) {
            return null;
        }
        try {
            return signIn.awaitCode();
        } finally {
            window.close();
        }
    }

    private void open() {
        if (signIn.isFinished()) {
            return;
        }
        Browser browser;
        try {
            shell = new Shell(display);
            shell.setText(BundleMessage.format("UI_DAVMAIL_GATEWAY"));
            shell.setSize(600, 600);
            shell.setLayout(new FillLayout());
            shell.addListener(SWT.Dispose, event -> {
                if (!signIn.isFinished()) {
                    signIn.fail("The AD FS sign-in window was closed.");
                }
            });
            Image icon = SwtGatewayTray.loadSwtImage("tray.png");
            if (icon != null) {
                shell.setImage(icon);
                shell.addListener(SWT.Dispose, event -> icon.dispose());
            }
            browser = new Browser(shell, SWT.WEBKIT);
        } catch (RuntimeException | LinkageError | SWTError e) {
            signIn.browserUnavailable();
            return;
        }

        try {
            BrowserFunction credentials = new BrowserFunction(browser, AdfsOAuthBrowser.PASSWORD_BRIDGE, true, new String[0]) {
                @Override
                public Object function(Object[] arguments) {
                    return signIn.takeCredentials(browser.getUrl(), arguments);
                }
            };
            browser.addLocationListener(new LocationAdapter() {
                @Override
                public void changing(LocationEvent event) {
                    // WebKitGTK does not set top on changing events. The exact callback and state
                    // identify this request even when the backend does not report the frame.
                    event.doit = signIn.allowNavigation(event.location);
                }

                @Override
                public void changed(LocationEvent event) {
                    if (event.top) {
                        signIn.documentCommitted(event.location);
                    }
                }
            });
            browser.addProgressListener(new ProgressAdapter() {
                @Override
                public void completed(ProgressEvent event) {
                    signIn.documentLoaded(browser.getUrl(), browser::evaluate);
                    if ((signIn.isPasswordSubmitted() || signIn.isFinished()) && !credentials.isDisposed()) {
                        credentials.dispose();
                    }
                }
            });
            browser.addAuthenticationListener(event -> event.doit = false);
            browser.addOpenWindowListener(event -> event.required = true);
            browser.addCloseWindowListener(event -> close());
            if (!signIn.isFinished() && browser.setUrl(signIn.getAuthorizeUri().toString())) {
                shell.open();
                shell.setActive();
            } else if (!signIn.isFinished()) {
                signIn.fail("DavMail could not open the AD FS sign-in page.");
            }
        } catch (RuntimeException | LinkageError | SWTError e) {
            signIn.fail("DavMail could not open the AD FS sign-in page.");
        }
    }

    private void close() {
        try {
            display.asyncExec(() -> {
                if (shell != null && !shell.isDisposed()) {
                    shell.dispose();
                }
            });
        } catch (RuntimeException e) {
            // The display may already have been disposed during gateway shutdown.
        }
    }
}

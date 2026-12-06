package labnet.fx;

import java.awt.AWTException;
import java.awt.Color;
import java.awt.EventQueue;
import java.awt.RenderingHints;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.image.BufferedImage;
import java.lang.reflect.InvocationTargetException;

/**
 * Step 10: a Windows notification when the chat window is minimised or another program is in front. JavaFX
 * has no notification API, so this uses the AWT system tray: a tray icon is added on first use and
 * {@link TrayIcon#displayMessage} shows the notification (Windows 10/11 show it as a toast). Clicking the
 * icon or the notification runs {@code onClick}. Every AWT call runs on the AWT event thread; the icon is
 * removed when the application stops, otherwise the AWT thread would keep the program running.
 */
final class DesktopNotifier implements AutoCloseable {
    private final Runnable onClick;
    private TrayIcon icon;                 // AWT event thread only
    private volatile boolean used, closed, unavailable;

    DesktopNotifier(Runnable onClick) { this.onClick = onClick; }

    /** False when the system has no tray (or it failed once); the caller then shows the in-window pop-up. */
    boolean available() { return !closed && !unavailable; }

    void show(String title, String text) {
        if (!available()) return;
        used = true;
        EventQueue.invokeLater(() -> {
            if (closed || unavailable) return;
            try {
                if (icon == null) {
                    if (!SystemTray.isSupported()) { unavailable = true; return; }
                    icon = new TrayIcon(image(), "PMS Chat");
                    icon.setImageAutoSize(true);
                    icon.addActionListener(event -> onClick.run());
                    SystemTray.getSystemTray().add(icon);
                }
                icon.displayMessage(title, text, TrayIcon.MessageType.NONE);
            } catch (AWTException | UnsupportedOperationException | SecurityException failure) {   // HeadlessException is an UnsupportedOperationException
                unavailable = true;
            }
        });
    }

    /** Removes the tray icon (application exit); waits briefly, so the AWT thread can end with the program. */
    @Override public void close() {
        if (closed) return;
        closed = true;
        if (!used) return;   // AWT was never started
        Runnable remove = () -> {
            if (icon != null) SystemTray.getSystemTray().remove(icon);
            icon = null;
        };
        try {
            if (EventQueue.isDispatchThread()) remove.run(); else EventQueue.invokeAndWait(remove);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (InvocationTargetException ignored) {
            // the tray is gone already
        }
    }

    /** The tray icon: a green circle like the theme (16×16, scaled by Windows). */
    private static BufferedImage image() {
        var image = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
        var g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(new Color(0x2f9c63));
        g.fillOval(1, 1, 30, 30);
        g.setColor(Color.WHITE);
        g.fillOval(9, 9, 14, 14);
        g.setColor(new Color(0x2f9c63));
        g.fillOval(13, 13, 6, 6);
        g.dispose();
        return image;
    }
}

package labnet.fx;

import java.awt.AWTException;
import java.awt.Color;
import java.awt.EventQueue;
import java.awt.SystemTray;
import java.awt.TrayIcon;
import java.awt.image.BufferedImage;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsEnvironment;
import java.awt.Insets;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import javax.swing.*;
import java.lang.reflect.InvocationTargetException;

/**
 * Step 10: a Windows notification when the chat window is minimised or another program is in front. JavaFX
 * has no notification API, so this uses the AWT system tray: a tray icon is added on first use.
 * On Windows an app-owned, non-focusable desktop card carries the Leafgram brand; other platforms
 * use {@link TrayIcon#displayMessage}. Clicking the
 * icon or the notification runs {@code onClick}. Every AWT call runs on the AWT event thread; the icon is
 * removed when the application stops, otherwise the AWT thread would keep the program running.
 */
final class DesktopNotifier implements AutoCloseable {
    private final Runnable onClick;
    private TrayIcon icon;                 // AWT event thread only
    private JWindow popup;
    private Timer dismissTimer;
    // AWT's Windows balloon takes its displayed application name from java.exe/javaw.exe.
    // A non-activating app-owned desktop card provides correct branding in the development launcher too.
    private static final boolean WINDOWS = System.getProperty("os.name","").startsWith("Windows");
    private volatile boolean used, closed, unavailable;

    /** Stores the callback to invoke when the user clicks a desktop alert. */
    DesktopNotifier(Runnable onClick) { this.onClick = onClick; }

    /** False when the system has no tray (or it failed once); the caller then shows the in-window pop-up. */
    boolean available() { return !closed && !unavailable; }

    /** Schedules a desktop notification with the given title and text when supported. */
    void show(String title, String text) {
        if (!available()) return;
        used = true;
        EventQueue.invokeLater(() -> {
            if (closed || unavailable) return;
            try {
                if (icon == null) {
                    if (!SystemTray.isSupported()) { unavailable = true; return; }
                    icon = new TrayIcon(image(), "Leafgram");
                    icon.setImageAutoSize(true);
                    icon.addActionListener(event -> onClick.run());
                    SystemTray.getSystemTray().add(icon);
                }
                if (WINDOWS && !Boolean.getBoolean("pms.nativeToast")) brandedToast(title,text);
                else icon.displayMessage(title, text, TrayIcon.MessageType.NONE);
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
            dismiss();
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

    /** Renders title and text in a desktop popup that leaves keyboard focus in the current window. */
    private void brandedToast(String title, String text) {
        dismiss();

        var config = GraphicsEnvironment
                .getLocalGraphicsEnvironment()
                .getDefaultScreenDevice()
                .getDefaultConfiguration();

        var window = new JWindow(config);
        popup = window;

        window.setFocusableWindowState(false);
        window.setAutoRequestFocus(false);
        window.setAlwaysOnTop(true);

        Color green = new Color(0x087F5B);
        Color darkGreen = new Color(0x145D45);
        Color lightGreen = new Color(0xDCFCE7);

        var panel = new JPanel(new BorderLayout());
        panel.setBackground(Color.WHITE);

        // Header
        var header = new JPanel(new BorderLayout(10, 0));
        header.setBackground(green);
        header.setBorder(
                BorderFactory.createEmptyBorder(12, 16, 12, 16)
        );

        var brand = new JLabel(
                "Leafgram",
                new ImageIcon(image().getScaledInstance(
                        28, 28, java.awt.Image.SCALE_SMOOTH)),
                SwingConstants.LEFT
        );

        brand.setForeground(Color.WHITE);
        brand.setFont(
                new Font(Font.SANS_SERIF, Font.BOLD, 16)
        );
        brand.setIconTextGap(10);

        var close = new JButton("×");
        close.setFont(
                new Font(Font.SANS_SERIF, Font.PLAIN, 24)
        );
        close.setForeground(Color.WHITE);
        close.setBackground(green);
        close.setBorderPainted(false);
        close.setContentAreaFilled(false);
        close.setFocusPainted(false);
        close.setFocusable(false);
        close.setToolTipText("Dismiss");
        close.setCursor(java.awt.Cursor.getPredefinedCursor(
                java.awt.Cursor.HAND_CURSOR));
        close.addActionListener(e -> dismiss());

        header.add(brand, BorderLayout.CENTER);
        header.add(close, BorderLayout.EAST);

        // Notification content
        var content = new JPanel(new BorderLayout(12, 6));
        content.setBackground(Color.WHITE);
        content.setBorder(
                BorderFactory.createEmptyBorder(14, 16, 14, 16)
        );

        var notificationIcon = new JLabel(
                new ImageIcon(image().getScaledInstance(
                        40, 40, java.awt.Image.SCALE_SMOOTH))
        );

        notificationIcon.setVerticalAlignment(SwingConstants.TOP);

        var message = new JPanel(new BorderLayout(0, 6));
        message.setOpaque(false);

        var headline = new JLabel();
        headline.putClientProperty("html.disable", Boolean.TRUE);
        headline.setText(title);
        headline.setForeground(darkGreen);
        headline.setFont(
                new Font(Font.SANS_SERIF, Font.BOLD, 14)
        );

        var body = new JTextArea(text);
        body.setEditable(false);
        body.setFocusable(false);
        body.setOpaque(false);
        body.setLineWrap(true);
        body.setWrapStyleWord(true);
        body.setFont(
                new Font(Font.SANS_SERIF, Font.PLAIN, 13)
        );
        body.setForeground(new Color(0x36594C));
        body.setColumns(28);
        body.setRows(4);

        message.add(headline, BorderLayout.NORTH);
        message.add(body, BorderLayout.CENTER);

        content.add(notificationIcon, BorderLayout.WEST);
        content.add(message, BorderLayout.CENTER);

        // Countdown indicator
        var progress = new JProgressBar(0, 6000);
        progress.setValue(6000);
        progress.setForeground(new Color(0x22B879));
        progress.setBackground(lightGreen);
        progress.setBorderPainted(false);
        progress.setPreferredSize(new Dimension(1, 4));

        panel.add(header, BorderLayout.NORTH);
        panel.add(content, BorderLayout.CENTER);
        panel.add(progress, BorderLayout.SOUTH);

        // Preserve notification click behavior
        MouseAdapter open = new MouseAdapter() {
            /** Dismisses the clicked popup and opens the associated notification. */
            @Override
            public void mouseClicked(MouseEvent e) {
                dismiss();
                onClick.run();
            }
        };

        for (var component : java.util.List.of(
                panel, header, brand, content,
                notificationIcon, message, headline, body)) {

            component.addMouseListener(open);
            component.setCursor(
                    java.awt.Cursor.getPredefinedCursor(
                            java.awt.Cursor.HAND_CURSOR)
            );
        }

        window.setContentPane(panel);
        window.pack();

        Rectangle bounds = config.getBounds();
        Insets inset = Toolkit.getDefaultToolkit()
                .getScreenInsets(config);

        int width = Math.min(
                380,
                bounds.width - inset.left - inset.right - 32
        );

        window.setSize(
                new Dimension(Math.max(180, width), 190)
        );

        // Rounded corners
        try {
            window.setShape(
                    new java.awt.geom.RoundRectangle2D.Double(
                            0, 0,
                            window.getWidth(),
                            window.getHeight(),
                            24, 24
                    )
            );
        } catch (UnsupportedOperationException ignored) {
            // Keep rectangular window if shaping is unsupported.
        }

        // Top-right corner
        window.setLocation(
                bounds.x + bounds.width
                        - inset.right - window.getWidth() - 20,
                bounds.y + inset.top + 20
        );

        window.setVisible(true);

        long startedAt = System.nanoTime();

        dismissTimer = new Timer(40, e -> {
            long elapsed = (System.nanoTime() - startedAt)
                    / 1_000_000L;

            int remaining = (int) Math.max(0, 6000 - elapsed);
            progress.setValue(remaining);

            if (remaining == 0) {
                dismiss();
            }
        });

        dismissTimer.start();
    }

    /** Stops the dismissal timer and removes the current popup. */
    private void dismiss() {
        if(dismissTimer!=null){dismissTimer.stop();dismissTimer=null;}
        if(popup!=null){popup.dispose();popup=null;}
    }

    /** Loads the bundled application image for desktop alerts. */
    private static BufferedImage image() {
        try {
            return javax.imageio.ImageIO.read(DesktopNotifier.class.getResource("leafgram.png"));
        } catch (java.io.IOException ignored) { /* minimal fallback */ }
        var image = new BufferedImage(32,32,BufferedImage.TYPE_INT_ARGB);
        var g=image.createGraphics();
        g.setColor(new Color(0x169665));
        g.fillRoundRect(0,0,32,32,12,12);
        g.dispose();
        return image;
    }
}

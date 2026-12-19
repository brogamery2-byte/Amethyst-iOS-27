package net.kdt.pojavlaunch.tools;

import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.Toolkit;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.io.File;

import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JTextArea;
import javax.swing.SwingUtilities;

/** Progress window for {@link HeadlessForgeInstaller}. Runs the install on a background thread. */
public final class ForgeInstallerWindow {
    private ForgeInstallerWindow() {
    }

    /** Shows the window and starts installing. Returns immediately. */
    public static void show(final File installerJar, final File mcDir) {
        SwingUtilities.invokeLater(new Runnable() {
            @Override
            public void run() {
                build(installerJar, mcDir);
            }
        });
    }

    private static void build(final File installerJar, final File mcDir) {
        final JFrame frame = new JFrame("Installing " + installerJar.getName());
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);

        final JTextArea area = new JTextArea();
        area.setEditable(false);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);

        final JProgressBar bar = new JProgressBar(0, 100);
        bar.setStringPainted(true);
        final JButton close = new JButton("Installing...");
        close.setEnabled(false);

        JPanel bottom = new JPanel(new BorderLayout(8, 8));
        bottom.add(bar, BorderLayout.CENTER);
        bottom.add(close, BorderLayout.EAST);
        frame.getContentPane().setLayout(new BorderLayout(8, 8));
        frame.getContentPane().add(new JScrollPane(area), BorderLayout.CENTER);
        frame.getContentPane().add(bottom, BorderLayout.SOUTH);

        Dimension screen = Toolkit.getDefaultToolkit().getScreenSize();
        frame.setSize(screen.width, screen.height);
        frame.setLocation(0, 0);
        frame.setVisible(true);

        final int[] exitCode = {1};
        close.addActionListener(new ActionListener() {
            @Override
            public void actionPerformed(ActionEvent e) {
                System.exit(exitCode[0]);
            }
        });

        final HeadlessForgeInstaller.Listener listener = new HeadlessForgeInstaller.Listener() {
            @Override
            public void log(final String line) {
                SwingUtilities.invokeLater(new Runnable() {
                    @Override
                    public void run() {
                        area.append(line + "\n");
                        area.setCaretPosition(area.getDocument().getLength());
                    }
                });
            }

            @Override
            public void progress(final int done, final int total) {
                SwingUtilities.invokeLater(new Runnable() {
                    @Override
                    public void run() {
                        bar.setMaximum(Math.max(total, 1));
                        bar.setValue(done);
                    }
                });
            }
        };

        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                try {
                    HeadlessForgeInstaller.install(installerJar, mcDir, listener);
                    ok = true;
                    listener.log("\nDone. Tap Close, then fully quit and reopen Amethyst before you launch the game.");
                } catch (Throwable t) {
                    t.printStackTrace();
                    listener.log("\nThe install failed: " + t.getMessage());
                    if (t instanceof UnsupportedClassVersionError) {
                        listener.log("This installer needs a newer Java. Choose a newer runtime for running jars in Settings.");
                    }
                }
                final boolean success = ok;
                SwingUtilities.invokeLater(new Runnable() {
                    @Override
                    public void run() {
                        exitCode[0] = success ? 0 : 1;
                        close.setText("Close");
                        close.setEnabled(true);
                        frame.getRootPane().setDefaultButton(close);
                    }
                });
            }
        }, "Forge-Installer");
        worker.start();
    }
}

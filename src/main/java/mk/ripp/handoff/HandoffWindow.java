package mk.ripp.handoff;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JTextArea;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import java.awt.BorderLayout;
import java.awt.Desktop;
import java.awt.FlowLayout;
import java.awt.GridLayout;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.nio.file.Path;
import java.text.NumberFormat;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;

public final class HandoffWindow {
    private final JFrame frame = new JFrame("Download with RIPP");
    private final JTextField name = field();
    private final JTextField size = field();
    private final JTextField folderField = field();
    private final JTextArea status = new JTextArea(3, 48);
    private final JButton browse = new JButton("Browse…");
    private final JButton action = new JButton("Download");
    private final JButton stop = new JButton("Stop");
    private final JProgressBar progress = new JProgressBar();
    private final DownloadLink link;
    private final CountDownLatch closed = new CountDownLatch(1);
    private Path folder = Path.of(System.getProperty("user.home"), "Downloads");
    private Path savedPartial;
    private DesktopDownload download;
    private SwingWorker<?, ?> loading;
    private boolean transferring;
    private boolean finished;
    private boolean closeWhenStopped;
    private volatile boolean stopping;

    public static void open(String[] arguments) {
        SwingUtilities.invokeLater(() -> {
            try {
                if (arguments.length != 1) {
                    throw new IllegalArgumentException("Open one RIPP download link at a time.");
                }
                new HandoffWindow(DownloadLink.parse(arguments[0])).load();
            } catch (IllegalArgumentException e) {
                JOptionPane.showMessageDialog(null, e.getMessage(), "RIPP download", JOptionPane.ERROR_MESSAGE);
            }
        });
    }

    public static void openCatalogue() {
        SwingUtilities.invokeLater(() -> {
            try {
                Desktop.getDesktop().browse(CatalogueHandoff.catalogueBase());
            } catch (IOException | UnsupportedOperationException e) {
                JOptionPane.showMessageDialog(null, message(e), "RIPP catalogue", JOptionPane.ERROR_MESSAGE);
            }
        });
    }

    public static void inspect(String argument) throws Exception {
        var link = DownloadLink.parse(argument);
        var result = CatalogueHandoff.resolve(link);
        System.out.printf("%s %s %s %s (%d bytes)%n", link.trackerId(), link.ripId(), result.tracker(),
                result.metadata().getFileName(), result.metadata().getFileSize());
    }

    private HandoffWindow(DownloadLink link) {
        this.link = link;
        var tracker = field();
        tracker.setText(link.trackerId());
        var fields = new JPanel(new GridLayout(0, 2, 8, 4));
        addRow(fields, "File", name);
        addRow(fields, "Size", size);
        addRow(fields, "Tracker", tracker);
        addRow(fields, "Destination folder", folderField);

        status.setEditable(false);
        status.setOpaque(false);
        status.setLineWrap(true);
        status.setWrapStyleWord(true);
        status.setFont(new JLabel().getFont());
        progress.setStringPainted(true);
        var buttons = new JPanel(new FlowLayout(FlowLayout.TRAILING));
        buttons.add(browse);
        buttons.add(action);
        stop.setVisible(false);
        buttons.add(stop);
        var feedback = new JPanel(new BorderLayout(0, 8));
        feedback.add(status, BorderLayout.NORTH);
        feedback.add(progress, BorderLayout.CENTER);
        feedback.add(buttons, BorderLayout.SOUTH);
        var content = new JPanel(new BorderLayout(0, 12));
        content.setBorder(BorderFactory.createEmptyBorder(16, 16, 12, 16));
        content.add(fields, BorderLayout.NORTH);
        content.add(feedback, BorderLayout.SOUTH);
        frame.setContentPane(content);
        frame.getRootPane().setDefaultButton(action);
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent event) {
                close();
            }
        });
        browse.addActionListener(event -> chooseFolder());
        stop.addActionListener(event -> requestStop());
        action.addActionListener(event -> {
            if (finished) {
                close();
            } else if (download == null) {
                load();
            } else {
                transfer();
            }
        });
        frame.pack();
        frame.setMinimumSize(frame.getSize());
        frame.setLocationByPlatform(true);
        frame.setVisible(true);
    }

    private void load() {
        enableActions(false);
        status.setText("Loading file details…");
        progress.setVisible(false);
        loading = new SwingWorker<Preview, Void>() {
            @Override
            protected Preview doInBackground() throws Exception {
                var prepared = new DesktopDownload(link, CatalogueHandoff.resolve(link));
                return new Preview(prepared, prepared.savedPartial());
            }

            @Override
            protected void done() {
                if (!frame.isDisplayable()) {
                    return;
                }
                try {
                    var preview = get();
                    download = preview.download();
                    savedPartial = preview.savedPartial();
                    if (savedPartial != null) {
                        folder = savedPartial.getParent();
                    }
                    name.setText(download.fileName());
                    size.setText(NumberFormat.getIntegerInstance().format(download.fileSize()) + " bytes");
                    showFolder();
                    updateDownloadAction();
                    enableActions(true);
                } catch (ExecutionException e) {
                    status.setText(message(e.getCause()));
                    action.setText("Retry");
                    action.setEnabled(true);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        loading.execute();
    }

    private void chooseFolder() {
        var chooser = new JFileChooser(folder.toFile());
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        if (chooser.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION) {
            folder = chooser.getSelectedFile().toPath().toAbsolutePath().normalize();
            showFolder();
            updateDownloadAction();
        }
    }

    private void updateDownloadAction() {
        action.setText(savedPartial != null && folder.equals(savedPartial.getParent()) ? "Resume" : "Download");
    }

    private void showFolder() {
        folderField.setText(folder.toString());
        folderField.setCaretPosition(0);
        status.setText(savedPartial == null ? "Choose where to save the file."
                : "Saved progress: " + savedPartial);
    }

    private void transfer() {
        if (savedPartial != null && !folder.equals(savedPartial.getParent())
                && JOptionPane.showConfirmDialog(frame, "Start a fresh download in the selected folder? The previous file will be kept.",
                "Change destination", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) {
            return;
        }
        stopping = false;
        transferring = true;
        enableActions(false);
        stop.setEnabled(true);
        stop.setVisible(true);
        status.setText("Preparing the download…");
        progress.setMaximum(Math.max(1, download.totalChunks()));
        progress.setValue(0);
        progress.setVisible(true);
        new SwingWorker<Path, Integer>() {
            private Path currentPartial = savedPartial;

            @Override
            protected Path doInBackground() throws Exception {
                try {
                    return download.transfer(folder, savedPartial, count -> publish(count), () -> stopping);
                } catch (Exception e) {
                    try {
                        currentPartial = download.savedPartial();
                    } catch (RuntimeException readFailure) {
                        e.addSuppressed(readFailure);
                    }
                    throw e;
                }
            }

            @Override
            protected void process(List<Integer> counts) {
                if (!transferring) {
                    return;
                }
                int count = counts.getLast();
                progress.setValue(count);
                if (!stopping) {
                    status.setText(count + " of " + download.totalChunks() + " chunks verified");
                }
            }

            @Override
            protected void done() {
                transferring = false;
                stop.setVisible(false);
                if (closeWhenStopped) {
                    dispose();
                    return;
                }
                savedPartial = currentPartial;
                try {
                    Path path = get();
                    finished = true;
                    progress.setValue(progress.getMaximum());
                    status.setText("Saved to " + path);
                    action.setText("Close");
                    action.setEnabled(true);
                    startSeeding(path);
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof CancellationException && cause.getSuppressed().length == 0) {
                        status.setText(savedPartial == null ? "Download stopped."
                                : "Download stopped. Saved progress: " + savedPartial);
                        updateDownloadAction();
                    } else {
                        String error = message(cause);
                        status.setText(savedPartial == null ? error : error + "\nSaved progress: " + savedPartial);
                        action.setText("Retry");
                    }
                    enableActions(true);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }.execute();
    }

    private void startSeeding(Path path) {
        Thread.ofPlatform().name("ripp-seeding").start(() -> {
            try {
                download.seed(() -> {
                    try {
                        closed.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            } catch (Exception | LinkageError e) {
                SwingUtilities.invokeLater(() -> {
                    if (frame.isDisplayable()) {
                        status.setText("Saved to " + path + "\nCould not announce the file for seeding.");
                    }
                });
            }
        });
    }

    private void requestStop() {
        stopping = true;
        stop.setEnabled(false);
        status.setText("Stopping the download…");
    }

    private void close() {
        if (transferring) {
            if (!stopping && JOptionPane.showConfirmDialog(frame, "Interrupt this download? Verified chunks can be resumed.",
                    "Interrupt download", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) {
                return;
            }
            if (transferring) {
                closeWhenStopped = true;
                requestStop();
                return;
            }
        }
        dispose();
    }

    private void dispose() {
        frame.dispose();
        if (loading != null) {
            loading.cancel(true);
        }
        closed.countDown();
    }

    private void enableActions(boolean enabled) {
        action.setEnabled(enabled);
        browse.setEnabled(enabled);
    }

    private static String message(Throwable error) {
        if (error instanceof LinkageError) {
            return "The WebRTC runtime could not start. Check the client installation.";
        }
        return error.getMessage() == null ? "The operation failed. Try again." : error.getMessage();
    }

    private static JTextField field() {
        var field = new JTextField(30);
        field.setEditable(false);
        return field;
    }

    private static void addRow(JPanel fields, String title, JTextField value) {
        var label = new JLabel(title);
        label.setLabelFor(value);
        fields.add(label);
        fields.add(value);
    }

    private record Preview(DesktopDownload download, Path savedPartial) {}
}

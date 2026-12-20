package mk.ripp.handoff;

import mk.ripp.config.DemoEnvironment;
import mk.ripp.rip.RipCreator;
import javax.swing.*;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.NumberFormat;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;

final class SeedWindow {
    private final JFrame frame;
    private final JTextField file = HandoffWindow.field();
    private final JTextField ripName = new JTextField(30);
    private final JTextField size = HandoffWindow.field();
    private final JTextField tracker = HandoffWindow.field();
    private final JLabel peers = new JLabel(" ");
    private final JTextArea status = new JTextArea(3, 48);
    private final JButton browse = new JButton("Browse…");
    private final JButton catalogue = new JButton("Open catalogue");
    private final boolean directLaunch;
    private final JButton action = new JButton("Start seeding");
    private final JButton close = new JButton("Cancel");
    private final CompletableFuture<Void> stop = new CompletableFuture<>();
    private SwingWorker<?, ?> preparation;
    private CatalogueHandoff.Target target;
    private Path selected;
    private long bytes;
    private DesktopSeed seed;
    private boolean sharing;
    private String saved = "";

    static boolean accepts(String uri) {
        return "ripp://seed".equalsIgnoreCase(uri) || "ripp://seed/".equalsIgnoreCase(uri);
    }

    static void open(boolean directLaunch) {
        var frame = new JFrame();
        frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        frame.setLocationByPlatform(true);
        var window = new SeedWindow(frame, directLaunch, true);
        frame.setVisible(true);
        window.load();
    }

    static void downloaded(JFrame frame, DesktopSeed seed) {
        var window = new SeedWindow(frame, false, false);
        window.seed = seed;
        window.saved = "Download complete. ";
        window.display(seed.file(), seed.metadata().getFileSize());
        window.tracker.setText(seed.target().tracker().toString());
        window.serve();
    }

    private SeedWindow(JFrame frame, boolean directLaunch, boolean publishing) {
        this.frame = frame;
        this.directLaunch = directLaunch;
        frame.setTitle("Seed with RIPP");
        var fields = new JPanel(new GridLayout(0, 2, 8, 4));
        if (publishing) HandoffWindow.addRow(fields, "Rip name", ripName);
        HandoffWindow.addRow(fields, "File", file);
        HandoffWindow.addRow(fields, "Size", size);
        HandoffWindow.addRow(fields, "Tracker", tracker);
        var buttons = new JPanel(new FlowLayout(FlowLayout.TRAILING));
        catalogue.setVisible(false);
        catalogue.addActionListener(event -> HandoffWindow.openCatalogue());
        buttons.add(catalogue);
        buttons.add(browse);
        buttons.add(close);
        buttons.add(action);
        status.setEditable(false);
        status.setOpaque(false);
        status.setLineWrap(true);
        status.setWrapStyleWord(true);
        status.setFont(peers.getFont());
        var feedback = new JPanel(new BorderLayout(0, 8));
        feedback.add(peers, BorderLayout.NORTH);
        feedback.add(status, BorderLayout.CENTER);
        feedback.add(buttons, BorderLayout.SOUTH);
        var panel = new JPanel(new BorderLayout(0, 12));
        panel.setBorder(BorderFactory.createEmptyBorder(16, 16, 12, 16));
        panel.add(fields, BorderLayout.NORTH);
        panel.add(feedback, BorderLayout.SOUTH);
        frame.setContentPane(panel);
        frame.getRootPane().setDefaultButton(action);
        frame.addWindowListener(new WindowAdapter() {
            @Override public void windowClosed(WindowEvent event) {
                stop.complete(null);
                if (preparation != null) preparation.cancel(true);
            }
        });
        browse.addActionListener(event -> choose());
        close.addActionListener(event -> frame.dispose());
        action.addActionListener(event -> {
            if (sharing) copy();
            else if (seed != null) serve();
            else if (target == null) load();
            else publishFile();
        });
        frame.pack();
        frame.setMinimumSize(frame.getSize());
    }

    private void load() {
        status.setText("Finding an available tracker…");
        prepare(() -> CatalogueHandoff.seedTarget(directLaunch), result -> {
            target = result;
            catalogue.setVisible(directLaunch && target.listed());
            tracker.setText(target.tracker().toString());
            ready();
        });
    }

    private <T> void prepare(Callable<T> task, Consumer<T> success) {
        action.setEnabled(false);
        preparation = new SwingWorker<T, Void>() {
            @Override protected T doInBackground() throws Exception {
                return task.call();
            }

            @Override protected void done() {
                if (!frame.isDisplayable()) return;
                try {
                    success.accept(get());
                } catch (ExecutionException e) {
                    browse.setEnabled(true);
                    ripName.setEditable(true);
                    failed(e.getCause());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        preparation.execute();
    }

    private void choose() {
        String folder = DemoEnvironment.load("RIPP_CLIENT_SEED_DIR").get("RIPP_CLIENT_SEED_DIR");
        var chooser = new JFileChooser(folder == null || folder.isBlank()
                ? Path.of(System.getProperty("user.home"), "Downloads").toFile() : Path.of(folder).toFile());
        if (chooser.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
        Path path = chooser.getSelectedFile().toPath().toAbsolutePath().normalize();
        try {
            if (!Files.isRegularFile(path) || !Files.isReadable(path)) throw new IOException();
            display(path, Files.size(path));
            if (target != null) ready();
        } catch (IOException e) {
            JOptionPane.showMessageDialog(frame, "Choose a readable file.", "RIPP", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void display(Path path, long length) {
        selected = path;
        bytes = length;
        file.setText(path.toString());
        file.setCaretPosition(file.getText().length());
        file.setToolTipText(path.toString());
        size.setText(NumberFormat.getIntegerInstance().format(bytes) + " bytes");
    }

    private void ready() {
        status.setText(selected == null ? "Choose a file to share."
                : "The tracker will receive the file name, size and any rip name you enter.");
        action.setText("Start seeding");
        action.setEnabled(selected != null);
    }

    private void publishFile() {
        String name;
        try {
            name = RipCreator.validateRipName(ripName.getText());
        } catch (IllegalArgumentException e) {
            status.setText(e.getMessage());
            ripName.requestFocusInWindow();
            return;
        }
        ripName.setEditable(false);
        browse.setEnabled(false);
        status.setText("Preparing the file and registering the rip…");
        prepare(() -> DesktopSeed.publish(target, selected, bytes, name), result -> {
            ripName.setText(name);
            seed = result;
            serve();
        });
    }

    private void serve() {
        browse.setVisible(false);
        close.setText("Close");
        action.setEnabled(false);
        status.setText(saved + "Connecting to the tracker…");
        Thread.ofPlatform().name("ripp-seeding").start(() -> {
            try {
                seed.serve(stop, () -> SwingUtilities.invokeLater(this::active),
                        count -> SwingUtilities.invokeLater(() -> peers.setText("Seeding  ·  " + count
                                + (count == 1 ? " peer connected" : " peers connected"))));
            } catch (Exception | LinkageError e) {
                SwingUtilities.invokeLater(() -> failed(e));
            }
        });
    }

    private void active() {
        sharing = true;
        peers.setText("Seeding  ·  0 peers connected");
        status.setText(saved + "Keep this window open to continue sharing your file.");
        close.setText("Stop seeding");
        action.setText(seed.target().listed() ? "Copy link" : "Copy rip ID");
        action.setEnabled(true);
    }

    private void failed(Throwable error) {
        sharing = false;
        peers.setText(" ");
        status.setText(saved + HandoffWindow.message(error));
        if (seed != null) close.setText("Close");
        action.setText("Retry");
        action.setEnabled(true);
    }

    private void copy() {
        try {
            var link = new StringSelection(seed.shareValue());
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(link, null);
            status.setText((seed.target().listed() ? "Link" : "Rip ID")
                    + " copied. Keep this window open to continue sharing your file.");
        } catch (IOException | IllegalStateException e) {
            status.setText("Could not copy to the clipboard. Try again.");
        }
    }
}

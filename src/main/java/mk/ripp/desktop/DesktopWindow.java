package mk.ripp.desktop;

import mk.ripp.config.DemoEnvironment;
import mk.ripp.config.TransferLimits;
import mk.ripp.file.FileSplitter;
import mk.ripp.file.model.FileMetadata;
import mk.ripp.store.SeedingRipStore;
import mk.ripp.tracker.TrackerClient;

import javax.swing.JButton;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.SpinnerNumberModel;
import javax.swing.Timer;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.Graphics;
import java.awt.GridLayout;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.net.URI;
import java.nio.file.Path;
import java.text.ParseException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;

public final class DesktopWindow {
    private final JFrame frame = new JFrame("RIPP");
    private final DefaultTableModel seedModel = model("File", "Tracker", "Rip ID", "Status");
    private final DefaultTableModel downloadModel = model("Destination", "Tracker", "Rip ID", "Status");
    private final JTable seeding = new JTable(seedModel);
    private final JTable downloads = new JTable(downloadModel);
    private final JTabbedPane tabs = new JTabbedPane();
    private final JLabel status = new JLabel(" ");
    private final DesktopClient client;
    private final DesktopInstance instance;
    private final Timer timer;
    private List<TrackerSession.SeedStatus> seedRows = List.of();
    private List<DesktopClient.DownloadStatus> downloadRows = List.of();
    private boolean closing;

    public static void open(String... args) {
        SwingUtilities.invokeLater(() -> {
            try {
                if (args.length > 1) throw new IllegalArgumentException("Expected one RIPP link.");
                var request = args.length == 0 ? null : Handoff.parse(args[0]);
                var instance = DesktopInstance.open();
                if (instance == null) {
                    if (request == null) JOptionPane.showMessageDialog(null, "RIPP is already running.");
                    else request.forward();
                    return;
                }
                openWindow(instance, request);
            } catch (Exception | LinkageError e) {
                showError(null, message(e));
            }
        });
    }

    private static void openWindow(DesktopInstance instance, Handoff request) throws Exception {
        DesktopClient client;
        try {
            client = new DesktopClient();
        } catch (Exception | LinkageError e) {
            instance.close();
            throw e;
        }
        var window = new DesktopWindow(client, instance);
        window.frame.setVisible(true);
        if (request != null) window.accept(request);
    }

    private void accept(Handoff request) {
        frame.setState(JFrame.NORMAL);
        frame.toFront();
        if (request.rip() == null) publish();
        else addDownload(request.rip().value());
    }

    private DesktopWindow(DesktopClient client, DesktopInstance instance) {
        this.client = client;
        this.instance = instance;
        var actions = new JPanel(new FlowLayout(FlowLayout.LEFT));
        actions.add(button("Publish rip", this::publish));
        actions.add(button("Add download", this::addDownload));
        tabs.addTab("Seeding", table(seeding, button("Copy rip URL", () -> {
            int row = seeding.getSelectedRow();
            if (row >= 0) {
                var seed = seedRows.get(row);
                copy(new RipUrl(seed.tracker(), seed.rip().id()).value());
            }
        }), button("Remove seed", this::removeSeed)));
        tabs.addTab("Downloads", table(downloads, button("Pause", () -> pauseSelected(true)),
                button("Resume", () -> pauseSelected(false)), button("Remove from queue", this::removeSelected)));
        frame.add(actions, BorderLayout.NORTH);
        frame.add(tabs, BorderLayout.CENTER);
        frame.add(status, BorderLayout.SOUTH);
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent event) {
                close();
            }
        });
        frame.setSize(960, 460);
        frame.setLocationByPlatform(true);
        timer = new Timer(700, event -> {
            try {
                refresh();
                if (!closing
                        && java.util.Arrays.stream(frame.getOwnedWindows()).noneMatch(java.awt.Window::isShowing)) {
                    var request = Handoff.poll();
                    if (request != null) accept(request);
                }
            } catch (RuntimeException | java.io.IOException e) {
                status.setText("Could not refresh the view: " + message(e));
            }
        });
        timer.start();
    }

    private void refresh() {
        var nextSeeds = client.seeds();
        if (!nextSeeds.equals(seedRows)) {
            int selected = seeding.getSelectedRow();
            var key = selected < 0 ? null : seedRows.get(selected);
            seedRows = nextSeeds;
            seedModel.setRowCount(0);
            for (var row : seedRows) {
                seedModel.addRow(new Object[] {row.rip().file(), row.tracker(), row.rip().id(), row.status()});
            }
            int index = key == null ? -1 : seedRows.indexOf(key);
            if (index >= 0) seeding.setRowSelectionInterval(index, index);
        }
        var nextDownloads = client.downloads();
        if (!nextDownloads.equals(downloadRows)) {
            int selected = downloads.getSelectedRow();
            var key = selected < 0 ? null : downloadRows.get(selected).key();
            downloadRows = nextDownloads;
            downloadModel.setRowCount(0);
            for (int i = 0; i < downloadRows.size(); i++) {
                var row = downloadRows.get(i);
                downloadModel.addRow(new Object[] {row.destination(), row.key().tracker(), row.key().id(), row.status()});
                if (row.key().equals(key)) downloads.setRowSelectionInterval(i, i);
            }
        }
    }

    private void publish() {
        var chooser = new JFileChooser(pickFolder().toFile());
        if (chooser.showOpenDialog(frame) != JFileChooser.APPROVE_OPTION) return;
        var file = chooser.getSelectedFile().toPath();
        var tracker = new JTextField(defaultTracker(), 34);
        var title = new JTextField(34);
        var chunkSize = new JSpinner(new SpinnerNumberModel(
                FileSplitter.DEFAULT_CHUNK_SIZE, 1, TransferLimits.MAX_CHUNK_BYTES, 1024));
        var fields = fields("Tracker URL", tracker, "Rip name (optional)", title);
        fields.add(new JLabel("Chunk size (bytes)"));
        fields.add(chunkSize);
        Object[] choices = {"Publish", "Cancel"};
        while (JOptionPane.showOptionDialog(frame, fields, "Publish " + file.getFileName(),
                JOptionPane.DEFAULT_OPTION, JOptionPane.PLAIN_MESSAGE, null, choices, choices[0]) == 0) {
            try {
                chunkSize.commitEdit();
                publish(file, title.getText(), tracker(tracker.getText()), (Integer) chunkSize.getValue());
                return;
            } catch (ParseException e) {
                showError(frame, "Enter a chunk size from 1 to " + TransferLimits.MAX_CHUNK_BYTES + " bytes.");
            } catch (IllegalArgumentException e) {
                showError(frame, message(e));
            }
        }
    }

    private void publish(Path file, String title, URI tracker, int chunkSize) {
        work("Publishing " + file.getFileName() + "…", () -> client.publish(tracker, file, title, chunkSize), id -> {
            tabs.setSelectedIndex(0);
            var url = new RipUrl(tracker, id).value();
            var field = new JTextField(url, 58);
            field.setEditable(false);
            var fields = labeledField("Rip URL", field);
            Object[] choices = {"Copy URL", "Close"};
            if (JOptionPane.showOptionDialog(frame, fields, "Published rip", JOptionPane.DEFAULT_OPTION,
                    JOptionPane.PLAIN_MESSAGE, null, choices, choices[0]) == 0) copy(url);
        });
    }

    private void addDownload() {
        addDownload("");
    }

    private void addDownload(String initialUrl) {
        var field = new JTextField(58) {
            @Override
            protected void paintComponent(Graphics graphics) {
                super.paintComponent(graphics);
                if (getDocument().getLength() == 0) {
                    graphics.setColor(getDisabledTextColor());
                    graphics.drawString(RipUrl.EXAMPLE, getInsets().left, getBaseline(getWidth(), getHeight()));
                }
            }
        };
        field.setText(initialUrl);
        field.getAccessibleContext().setAccessibleDescription("Example: " + RipUrl.EXAMPLE);
        var fields = labeledField("Rip URL", field);
        while (JOptionPane.showConfirmDialog(frame, fields, "Add download", JOptionPane.OK_CANCEL_OPTION)
                == JOptionPane.OK_OPTION) {
            try {
                var rip = RipUrl.parse(field.getText());
                work("Looking up rip…", () -> {
                    try (var tracker = new TrackerClient(rip.tracker())) {
                        return tracker.metadata(rip.ripId());
                    }
                }, metadata -> chooseDestination(rip.tracker(), rip.ripId(), metadata));
                return;
            } catch (IllegalArgumentException e) {
                showError(frame, message(e));
            }
        }
    }

    private void chooseDestination(URI address, UUID id, FileMetadata metadata) {
        work("Checking saved progress…", () -> {
            var download = new DesktopDownload(id, address, address.toASCIIString(), metadata);
            return download.savedPartial();
        }, partial -> {
            var chooser = new JFileChooser(pickFolder().toFile());
            chooser.setDialogTitle("Save download as");
            var suggestion = partial == null ? pickFolder().resolve(metadata.getFileName())
                    : partial.file().resolveSibling(partial.fileName());
            chooser.setSelectedFile(suggestion.toFile());
            if (chooser.showSaveDialog(frame) != JFileChooser.APPROVE_OPTION) return;
            work("Adding download…", () -> {
                client.enqueue(address, id, chooser.getSelectedFile().toPath().toAbsolutePath());
                return null;
            }, ignored -> tabs.setSelectedIndex(1));
        });
    }

    private void pauseSelected(boolean pause) {
        int row = downloads.getSelectedRow();
        if (row < 0) return;
        var key = downloadRows.get(row).key();
        work(pause ? "Pausing…" : "Resuming…", () -> {
            client.pause(key, pause);
            return null;
        }, ignored -> {});
    }

    private void removeSelected() {
        int row = downloads.getSelectedRow();
        if (row < 0) return;
        var key = downloadRows.get(row).key();
        work("Removing download from queue…", () -> {
            client.remove(key);
            return null;
        }, ignored -> {});
    }

    private void removeSeed() {
        int row = seeding.getSelectedRow();
        if (row < 0) return;
        var seed = seedRows.get(row);
        if (JOptionPane.showConfirmDialog(frame,
                "Stop sharing " + seed.rip().file().getFileName() + "? The file will stay on disk.",
                "Remove seed", JOptionPane.OK_CANCEL_OPTION) != JOptionPane.OK_OPTION) return;
        work("Removing seed…", () -> {
            client.removeSeed(seed.tracker(), seed.rip().id());
            return null;
        }, ignored -> refresh());
    }

    private void close() {
        if (closing) return;
        closing = true;
        timer.stop();
        frame.getContentPane().setVisible(false);
        frame.setTitle("RIPP — saving progress");
        new SwingWorker<Void, Void>() {
            @Override protected Void doInBackground() throws Exception {
                try (instance) {
                    client.close();
                }
                return null;
            }
            @Override protected void done() {
                try {
                    get();
                } catch (Exception e) {
                    showError(frame, message(e));
                } finally {
                    frame.dispose();
                }
            }
        }.execute();
    }

    private <T> void work(String busy, Callable<T> task, Consumer<T> completed) {
        status.setText(busy);
        new SwingWorker<T, Void>() {
            @Override protected T doInBackground() throws Exception {
                return task.call();
            }
            @Override protected void done() {
                if (closing) return;
                status.setText(" ");
                try {
                    completed.accept(get());
                } catch (Exception e) {
                    showError(frame, message(e));
                }
            }
        }.execute();
    }

    private void copy(String value) {
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(value), null);
        status.setText("Copied");
    }

    private static URI tracker(String value) {
        return SeedingRipStore.trackerUri(URI.create(value.strip()));
    }

    private static String defaultTracker() {
        return DemoEnvironment.tracker(DemoEnvironment.load()).toString();
    }

    private static Path pickFolder() {
        String configured = DemoEnvironment.load("RIPP_CLIENT_SEED_DIR").get("RIPP_CLIENT_SEED_DIR");
        return configured == null || configured.isBlank()
                ? Path.of(System.getProperty("user.home"), "Downloads") : Path.of(configured);
    }

    private static JPanel fields(String first, JTextField a, String second, JTextField b) {
        var fields = new JPanel(new GridLayout(0, 1, 4, 4));
        fields.add(new JLabel(first));
        fields.add(a);
        fields.add(new JLabel(second));
        fields.add(b);
        return fields;
    }

    private static JPanel labeledField(String label, JTextField field) {
        var panel = new JPanel(new GridLayout(0, 1, 4, 4));
        var title = new JLabel(label);
        title.setLabelFor(field);
        panel.add(title);
        panel.add(field);
        return panel;
    }

    private static JPanel table(JTable table, JButton... buttons) {
        table.setSelectionMode(javax.swing.ListSelectionModel.SINGLE_SELECTION);
        var panel = new JPanel(new BorderLayout());
        var actions = new JPanel(new FlowLayout(FlowLayout.LEFT));
        for (var button : buttons) actions.add(button);
        panel.add(new JScrollPane(table), BorderLayout.CENTER);
        panel.add(actions, BorderLayout.SOUTH);
        return panel;
    }

    private JButton button(String label, Runnable action) {
        var button = new JButton(label);
        button.addActionListener(event -> {
            try {
                action.run();
            } catch (RuntimeException e) {
                showError(frame, message(e));
            }
        });
        return button;
    }

    private static DefaultTableModel model(String... columns) {
        return new DefaultTableModel(columns, 0) {
            @Override public boolean isCellEditable(int row, int column) {
                return false;
            }
        };
    }

    static String message(Throwable error) {
        while (error instanceof ExecutionException && error.getCause() != null) error = error.getCause();
        return error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
    }

    private static void showError(JFrame parent, String message) {
        JOptionPane.showMessageDialog(parent, message, "RIPP", JOptionPane.ERROR_MESSAGE);
    }
}

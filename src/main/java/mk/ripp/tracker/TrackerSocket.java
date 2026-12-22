package mk.ripp.tracker;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import mk.ripp.tracker.model.Announce;
import mk.ripp.tracker.model.AnnounceResult;
import mk.ripp.tracker.model.ClientMessage;
import mk.ripp.tracker.model.IncomingAnswer;
import mk.ripp.tracker.model.IncomingOffer;
import mk.ripp.tracker.model.OutgoingAnswer;
import mk.ripp.tracker.model.OutgoingOffer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

public class TrackerSocket implements WebSocket.Listener, AutoCloseable {
    private static final long ANNOUNCE_TIMEOUT_SECONDS = 5;
    private final ObjectMapper json = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private final StringBuilder incoming = new StringBuilder();
    private final HttpClient http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
    private final URI wsUri;
    private volatile WebSocket socket;
    private volatile Consumer<IncomingOffer> offers;
    private volatile Consumer<IncomingAnswer> answers;
    private final CompletableFuture<Void> disconnected = new CompletableFuture<>();
    private final AtomicReference<CompletableFuture<AnnounceResult>> pendingAnnounce = new AtomicReference<>();

    public CompletableFuture<Void> disconnected() {
        return disconnected.copy();
    }

    public boolean isDisconnected() {
        return disconnected.isDone();
    }

    @Override
    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
        markDisconnected(new IllegalStateException("Tracker WebSocket closed: " + statusCode));
        return null;
    }

    @Override
    public void onError(WebSocket webSocket, Throwable error) {
        markDisconnected(error);
    }

    private void markDisconnected(Throwable error) {
        disconnected.complete(null);
        var pending = pendingAnnounce.get();
        if (pending != null) pending.completeExceptionally(error);
    }

    public TrackerSocket(URI baseUri) {
        String scheme = "https".equalsIgnoreCase(baseUri.getScheme()) ? "wss" : "ws";
        String path = baseUri.getRawPath();
        this.wsUri = URI.create(scheme + "://" + baseUri.getRawAuthority() + path
                + (path.endsWith("/") ? "" : "/") + "ws");
    }

    public void onOffer(Consumer<IncomingOffer> offers) {
        this.offers = offers;
    }

    public void onAnswer(Consumer<IncomingAnswer> answers) {
        this.answers = answers;
    }

    public void connect() throws InterruptedException, ExecutionException {
        http.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .buildAsync(wsUri, this)
                .get();
    }

    @Override
    public void close() {
        markDisconnected(new IllegalStateException("Tracker session was closed."));
        offers = ignored -> {};
        answers = ignored -> {};
        WebSocket webSocket = socket;
        socket = null;
        if (webSocket != null) {
            webSocket.abort();
        }
        http.shutdownNow();
    }

    public AnnounceResult announce(List<UUID> rips)
            throws InterruptedException, ExecutionException, TimeoutException {
        var requested = List.copyOf(rips);
        var pending = new CompletableFuture<AnnounceResult>();
        if (!pendingAnnounce.compareAndSet(null, pending)) {
            throw new IllegalStateException("An announce is already pending.");
        }
        try {
            if (isDisconnected()) throw new IllegalStateException("Tracker WebSocket is closed.");
            send(new Announce(requested));
            var result = pending.get(ANNOUNCE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            result.checkAgainst(requested);
            return result;
        } finally {
            pendingAnnounce.compareAndSet(pending, null);
        }
    }

    public void announceWithoutResult(List<UUID> rips) {
        send(new Announce(rips));
    }

    public void offer(UUID to, UUID ripId, String sdp) {
        send(new OutgoingOffer(to, ripId, sdp));
    }

    public void answer(UUID to, String sdp) {
        send(new OutgoingAnswer(to, sdp));
    }

    private synchronized void send(ClientMessage message) {
        try {
            String text = json.writerFor(ClientMessage.class).writeValueAsString(message);
            socket.sendText(text, true).join();
        } catch (Exception e) {
            throw new IllegalStateException("Could not send " + message.getClass().getSimpleName(), e);
        }
    }

    @Override
    public void onOpen(WebSocket webSocket) {
        socket = webSocket;
        webSocket.request(1);
    }

    @Override
    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
        incoming.append(data);
        if (last) {
            String text = incoming.toString();
            incoming.setLength(0);
            onMessage(text);
        }
        webSocket.request(1);
        return null;
    }

    private void onMessage(String text) {
        try {
            JsonNode message = json.readTree(text);
            switch (message.path("type").asText()) {
                case "offer" -> onIncomingOffer(message);
                case "answer" -> onIncomingAnswer(message);
                case "announceResult" -> onAnnounceResult(message);
                default -> System.out.println(text);
            }
        } catch (Exception e) {
            System.err.println("Could not handle tracker message " + text + ": " + e.getMessage());
        }
    }

    private void onAnnounceResult(JsonNode message) {
        var pending = pendingAnnounce.get();
        if (pending == null) return;
        try {
            pending.complete(json.treeToValue(message, AnnounceResult.class));
        } catch (Exception e) {
            pending.completeExceptionally(e);
        }
    }

    private void onIncomingOffer(JsonNode message) throws Exception {
        offers.accept(json.treeToValue(message, IncomingOffer.class));
    }

    private void onIncomingAnswer(JsonNode message) throws Exception {
        answers.accept(json.treeToValue(message, IncomingAnswer.class));
    }
}
